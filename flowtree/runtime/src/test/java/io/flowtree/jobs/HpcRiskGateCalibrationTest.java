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
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static io.flowtree.jobs.HpcRiskGate.Signal;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Calibrates {@link HpcRiskGate} against two violations that reached the owner's review after every
 * automated check had passed them. Each fixture reconstructs the diff that introduced the violation;
 * the gate must flag it, name the rule it breaks, and the review must hand that rule to its sessions
 * with the owner's objection.
 *
 * <ul>
 *   <li>{@code StateDictionary.moveToKernelMemory} (pull request 1369) took the kernel memory
 *       provider from {@code Hardware.getLocalHardware()} and reallocated every weight onto it:
 *       application code choosing where data lives.</li>
 *   <li>{@code MeshData.closestHit} (pull request 881) evaluated its closest-hit graph inside a
 *       library class: evaluation below the top of the call stack.</li>
 * </ul>
 */
public class HpcRiskGateCalibrationTest extends TestSuiteBase {

	/** The resource directory, relative to this class, holding the reconstructed diffs. */
	private static final String FIXTURES = "hpc-calibration/";

	/** The gate under test. */
	private final HpcRiskGate gate = new HpcRiskGate();

	/** The shipped rules catalogue. */
	private final HpcDesignRuleCatalogue catalogue = HpcDesignRuleCatalogue.load();

	/**
	 * The gate flags the device choice in {@code StateDictionary.moveToKernelMemory}, and the review
	 * tests it against the rule that application code never chooses a device or memory provider.
	 *
	 * @throws IOException if the fixture cannot be read
	 */
	@Test(timeout = 30000)
	public void stateDictionaryMoveToKernelMemoryIsFlagged() throws IOException {
		EnumSet<Signal> signals = flag("state-dictionary-move-to-kernel-memory.diff");
		assertTrue("the device choice must be flagged, got " + signals, signals.contains(Signal.DEVICE_CHOICE));
		assertReviewedAgainst(signals, "no-device-choice", "moving assets to the right device at the right time");
	}

	/**
	 * The gate flags the {@code evaluate()} in {@code MeshData.closestHit}, and the review tests it
	 * against the rule that library code returns producers and never evaluates below the top of the
	 * call stack.
	 *
	 * @throws IOException if the fixture cannot be read
	 */
	@Test(timeout = 30000)
	public void meshDataClosestHitEvaluateIsFlagged() throws IOException {
		EnumSet<Signal> signals = flag("mesh-data-closest-hit-evaluate.diff");
		assertTrue("the evaluation must be flagged, got " + signals, signals.contains(Signal.EVALUATION));
		assertReviewedAgainst(signals, "no-evaluation-below-top", "Why was this use of evaluate() not blocked?");
	}

	/**
	 * Runs the gate over a fixture's added lines, as the review does for an existing production
	 * class.
	 *
	 * @param fixture the fixture's file name
	 * @return the signals that fired
	 * @throws IOException if the fixture cannot be read
	 */
	private EnumSet<Signal> flag(String fixture) throws IOException {
		List<String> added = ChangedClassReviewRule.addedLines(read(fixture));
		assertTrue("fixture " + fixture + " adds no lines", !added.isEmpty());
		return gate.evaluate(false, false, added, null);
	}

	/**
	 * Asserts that the rules the signals select include the given rule, and that the catalogue text
	 * handed to the sessions for it carries the owner's quoted objection.
	 *
	 * @param signals the signals that fired
	 * @param rule    the rule the violation breaks
	 * @param quote   part of the owner's objection
	 */
	private void assertReviewedAgainst(EnumSet<Signal> signals, String rule, String quote) {
		Set<String> rules = HpcRiskGate.rulesFor(signals);
		assertTrue("the review must test " + rule + ", got " + rules, rules.contains(rule));
		String rendered = catalogue.render(rules);
		assertTrue("the rule text must reach the sessions", rendered.contains("## " + rule + ":"));
		assertTrue("the owner's objection must reach the sessions", rendered.contains(quote));
	}

	/**
	 * Reads a fixture.
	 *
	 * @param fixture the fixture's file name
	 * @return its text
	 * @throws IOException if it cannot be read
	 */
	private String read(String fixture) throws IOException {
		try (InputStream in = HpcRiskGateCalibrationTest.class.getResourceAsStream(FIXTURES + fixture)) {
			assertNotNull("missing fixture " + fixture, in);
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}
}
