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

package io.flowtree.controller;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.List;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link PromptTestInstructionLinter}: the controller-side check that closes the
 * direct {@code /api/submit} bypass of {@code ar-manager}'s
 * {@code lint_prompt_for_broad_test_instructions}, mirroring
 * tools/mcp/manager/test_execution_limits.py's coverage of the Python-side linter.
 */
public class PromptTestInstructionLinterTest extends TestSuiteBase {

	/** Runs the linter on {@code prompt} and returns the violations found. */
	private List<String> violationsFor(String prompt) {
		return new PromptTestInstructionLinter(prompt).lint().getViolations();
	}

	/** An empty prompt has no violations. */
	@Test(timeout = 10000)
	public void emptyPromptHasNoViolations() {
		assertTrue(violationsFor("").isEmpty());
	}

	/** A null prompt has no violations. */
	@Test(timeout = 10000)
	public void nullPromptHasNoViolations() {
		assertTrue(violationsFor(null).isEmpty());
	}

	/** A prompt naming a specific failing test is accepted. */
	@Test(timeout = 10000)
	public void promptNamingSpecificTestAccepted() {
		assertTrue(violationsFor("Fix FooTest#testBar, which is failing on this branch.").isEmpty());
	}

	/** "run the full test suite" is a forbidden phrase. */
	@Test(timeout = 10000)
	public void fullTestSuitePhraseRejected() {
		assertFalse(violationsFor("Please run the full test suite before merging.").isEmpty());
	}

	/** "run all tests" is a forbidden phrase. */
	@Test(timeout = 10000)
	public void runAllTestsPhraseRejected() {
		assertFalse(violationsFor("Once done, run all tests to confirm.").isEmpty());
	}

	/** "run the engine/utils module tests" is a forbidden phrase. */
	@Test(timeout = 10000)
	public void moduleTestsPhraseRejected() {
		assertFalse(violationsFor("Run the engine/utils module tests after your change.").isEmpty());
	}

	/** "running the engine/utils shard" is a forbidden phrase. */
	@Test(timeout = 10000)
	public void shardPhraseRejected() {
		assertFalse(violationsFor("Try running the engine/utils shard to be sure.").isEmpty());
	}

	/** An AR_TEST_GROUP reference is forbidden. */
	@Test(timeout = 10000)
	public void arTestGroupReferenceRejected() {
		assertFalse(violationsFor("Set AR_TEST_GROUP=2 and confirm it passes.").isEmpty());
	}

	/** "mvn test" with no Class#method selector is forbidden. */
	@Test(timeout = 10000)
	public void mvnTestWithoutSelectorRejected() {
		assertFalse(violationsFor("Run mvn test -pl engine/utils to check your fix.").isEmpty());
	}

	/** The old matcher required the test phase immediately after the launcher, so tokens like a
	 * module flag in between let a broad command slip past undetected. */
	@Test(timeout = 10000)
	public void mvnTestWithModuleFlagBetweenLauncherAndPhaseRejected() {
		assertFalse(violationsFor("Run mvn -pl engine/utils test to check your fix.").isEmpty());
	}

	/** Same adjacency gap for a preceding lifecycle goal: "mvn clean test" is exactly as broad
	 * as "mvn test" even though "test" does not immediately follow "mvn". */
	@Test(timeout = 10000)
	public void mvnCleanTestWithGoalBetweenLauncherAndPhaseRejected() {
		assertFalse(violationsFor("Run mvn clean test to check your fix.").isEmpty());
	}

	/** A quoted option value is a self-contained argument the command reads past; its closing
	 * quote must not end the scan before the test phase, or the guard is bypassed. */
	@Test(timeout = 10000)
	public void mvnTestWithQuotedOptionValueRejected() {
		assertFalse(violationsFor("Run mvn -pl \"engine/utils\" test to check your fix.").isEmpty());
		assertFalse(violationsFor("Run mvn -pl 'engine/utils' test to check your fix.").isEmpty());
	}

	/** A non-ASCII separator between the launcher and the test phase (here a non-breaking space)
	 * must still tokenize into the same words the submit-side linter sees, or the controller
	 * accepts a broad command the submit path rejects. Java's bare {@code \s} is ASCII-only, so
	 * this exercises the Unicode-aware command tokenizer. */
	@Test(timeout = 10000)
	public void mvnTestWithNonBreakingSpaceSeparatorRejected() {
		assertFalse(violationsFor("Run mvn\u00a0test -pl engine/utils to check your fix.").isEmpty());
	}

	/** Protocol parsing must be locale-independent, like Python's {@code str.lower()}. Under a
	 * Turkish default locale {@code "VERIFY".toLowerCase()} maps the uppercase I to a dotless i,
	 * so the result is not {@code "verify"} and a default-locale lowercasing would fail to
	 * recognize the broad phase and let the command through. The linter lowercases with
	 * {@link Locale#ROOT}, so the command is rejected under any default locale. */
	@Test(timeout = 10000)
	public void mvnTestPhaseRecognizedUnderTurkishLocale() {
		Locale previous = Locale.getDefault();
		try {
			Locale.setDefault(new Locale("tr", "TR"));
			assertFalse(violationsFor("Run mvn VERIFY to check your fix.").isEmpty());
			assertFalse(violationsFor("Run mvn INSTALL -pl engine/utils to check your fix.").isEmpty());
		} finally {
			Locale.setDefault(previous);
		}
	}

	/** A quoted launcher attaches its closing quote to the launcher word; the command scan must
	 * consume that quote and still read the "test" phase rather than stopping on a quote-only
	 * token, or a direct {@code /api/submit} prompt such as {@code Run "mvn" test} bypasses the
	 * guard the submit-side linter enforces. */
	@Test(timeout = 10000)
	public void mvnTestWithQuotedLauncherRejected() {
		assertFalse(violationsFor("Run \"mvn\" test to check your fix.").isEmpty());
		assertFalse(violationsFor("Run 'mvn' test to check your fix.").isEmpty());
		assertFalse(violationsFor("Run `mvn` test to check your fix.").isEmpty());
	}

	/** A command split across lines whose continuation is introduced by a non-ASCII separator
	 * (here a non-breaking space before the lifecycle phase) must be joined and linted the same
	 * way the submit-side linter joins it; {@link String#trim()} and bare {@code \s} are
	 * ASCII-only, so the continuation check uses the Unicode-aware whitespace class. */
	@Test(timeout = 10000)
	public void mvnTestContinuationWithNonBreakingSpaceRejected() {
		assertFalse(violationsFor("Run mvn\n\u00a0test -pl engine/utils to check your fix.").isEmpty());
	}

	/** "mvn test -Dtest=Class#method" is accepted. */
	@Test(timeout = 10000)
	public void mvnTestWithSelectorAccepted() {
		assertTrue(violationsFor("Run mvn test -Dtest=FooTest#testBar -pl engine/utils.").isEmpty());
	}

	/** "mvn test -DskipTests" is accepted -- a build, not a test run. */
	@Test(timeout = 10000)
	public void mvnTestWithSkipTestsAccepted() {
		assertTrue(violationsFor("Run mvn test -DskipTests -pl engine/utils to confirm it builds.").isEmpty());
	}

	/** In prose, a trailing sentence period after the skip value is punctuation, not part of the
	 * value: "-DskipTests=true." at the end of a sentence still reads as a skip in the prompt
	 * path (unlike a real command token, where "true." is Maven's literal value). */
	@Test(timeout = 10000)
	public void skipTestsTrueEndingASentenceAccepted() {
		assertTrue(violationsFor("Build only: run mvn verify -DskipTests=true.").isEmpty());
	}

	/** A later "-DskipTests=false" overriding an earlier "-DskipTests=true" mention in the same
	 * fragment must not be exempted: Maven's last-value-wins semantics mean tests still run. */
	@Test(timeout = 10000)
	public void laterSkipTestsFalseOverridesEarlierTrueMentionRejected() {
		assertFalse(violationsFor(
				"Run mvn verify -DskipTests=true -DskipTests=false to confirm.").isEmpty());
	}

	/** "-DskipTestsFoo" is a DIFFERENT Maven property; the bare skip matcher must not read
	 * "-DskipTests" out of it and wrongly exempt the broad "mvn verify" instruction. */
	@Test(timeout = 10000)
	public void skipTestsPrefixedPropertyStillRejected() {
		assertFalse(violationsFor(
				"Run mvn verify -DskipTestsFoo to confirm it builds.").isEmpty());
	}

	/** The same property-boundary rule applies to "-Dmaven.test.skip": a longer, distinct
	 * property must not be read as the bare skip flag. */
	@Test(timeout = 10000)
	public void mavenTestSkipPrefixedPropertyStillRejected() {
		assertFalse(violationsFor(
				"Run mvn verify -Dmaven.test.skipFoo to confirm it builds.").isEmpty());
	}

	/** A later, broader "-Dtest=" occurrence overriding an earlier narrow one must still be
	 * flagged, since Maven uses the later property value. The later value here is a wildcard,
	 * which has no ceiling at all -- a bare class name would not do, since naming one class is
	 * itself a bounded run. */
	@Test(timeout = 10000)
	public void laterBroaderDtestOverrideRejected() {
		assertFalse(violationsFor(
				"Run mvn test -Dtest=Foo#bar -Dtest=Whole* to confirm.").isEmpty());
	}

	/** Naming a class, or a few classes, is a bounded run and must not be flagged. */
	@Test(timeout = 10000)
	public void boundedClassMentionsAccepted() {
		assertTrue(violationsFor("Run mvn test -Dtest=NotifierRegistryTest to confirm.").isEmpty());
		assertTrue(violationsFor("Run mvn test -Dtest=A,B,C,D,E to confirm.").isEmpty());
	}

	/** A repeated {@code -Dtest} where EVERY value is bounded is accepted: the command validator,
	 * the Python linter's {@code _has_bounding_selector}, and {@link PromptTestInstructionLinter}'s
	 * {@code hasBoundedSelector} all judge each value in isolation and agree it is a bounded run
	 * (Maven uses only the last value, itself a narrow one). This pins the aligned "every value
	 * bounded" rule so that exempting the fragment does not depend on {@code dtestBroadValue}
	 * running afterwards -- it has no broad value to catch here. */
	@Test(timeout = 10000)
	public void repeatedBoundedDtestMentionsAccepted() {
		assertTrue(violationsFor("Run mvn test -Dtest=FooTest -Dtest=BarTest to confirm.").isEmpty());
	}

	/** Beyond the class cap the mention is a suite run and must be flagged. */
	@Test(timeout = 10000)
	public void mentionAboveTheClassCapRejected() {
		assertFalse(violationsFor("Run mvn test -Dtest=A,B,C,D,E,F to confirm.").isEmpty());
	}

	/** A "-Dtest=Class#method1+method2" mention using Surefire's "+" method-list separator runs
	 * both methods in one invocation, so it must be flagged like the comma form. */
	@Test(timeout = 10000)
	public void surefirePlusMethodSeparatorDtestMentionRejected() {
		assertFalse(violationsFor(
				"Run mvn test -Dtest=FooTest#bar+qux to confirm.").isEmpty());
	}

	/** Surefire's "!" negation and "%regex[...]" selectors can run many tests despite naming one
	 * "#"-bearing entry, so a prompt mentioning either must be flagged. */
	@Test(timeout = 10000)
	public void surefireNegationAndRegexDtestMentionsRejected() {
		assertFalse(violationsFor("Run mvn test -Dtest=!FooTest#bar to confirm.").isEmpty());
		assertFalse(violationsFor("Run mvn test -Dtest=%regex[Foo|Bar]#bar to confirm.").isEmpty());
		assertFalse(violationsFor("Run mvn test -Dtest=FooTest#test? to confirm.").isEmpty());
	}

	/** Quotation marks and sentence punctuation after an exact selector are prose, not part of
	 * the selector, and must not make a narrow mention read as broad. */
	@Test(timeout = 10000)
	public void narrowDtestMentionFollowedByProsePunctuationAccepted() {
		assertTrue(violationsFor("Run `mvn test -pl engine/utils -Dtest=FooTest#bar`.").isEmpty());
		assertTrue(violationsFor("Run mvn test -pl engine/utils -Dtest=FooTest#bar.").isEmpty());
		assertTrue(violationsFor("(run mvn test -pl engine/utils -Dtest=FooTest#bar)").isEmpty());
		assertTrue(violationsFor("Run \"mvn test -pl engine/utils -Dtest=FooTest#bar\";").isEmpty());
	}

	/** "python3 -m unittest discover" is forbidden. */
	@Test(timeout = 10000)
	public void unittestDiscoverPhraseRejected() {
		assertFalse(violationsFor("Run python3 -m unittest discover in that directory.").isEmpty());
	}

	/** "python3 -m unittest tests.test_foo.FooTest.test_bar" is accepted. */
	@Test(timeout = 10000)
	public void unittestSingleMethodPhraseAccepted() {
		assertTrue(violationsFor("Run python3 -m unittest tests.test_foo.FooTest.test_bar.").isEmpty());
	}

	/** A prompt naming TWO dotted test ids for the same unittest invocation still runs both
	 * tests together, even though each individually names a single dotted id -- a bare "a dotted
	 * id is present somewhere" check would miss this. */
	@Test(timeout = 10000)
	public void unittestTwoDottedIdsPhraseRejected() {
		assertFalse(violationsFor(
				"Run python3 -m unittest tests.test_foo.FooTest.test_bar "
						+ "tests.test_baz.BazTest.test_qux.").isEmpty());
	}

	/** An interpreter option before {@code -m} (here {@code -O}) breaks the literal
	 * {@code python3 -m} sequence; the matcher must still recognize the unittest discover run,
	 * matching the pytest matcher and the command-side {@code _index_of_module_flag}. */
	@Test(timeout = 10000)
	public void unittestDiscoverWithInterpreterOptionPhraseRejected() {
		assertFalse(violationsFor(
				"Run python3 -O -m unittest discover in that directory.").isEmpty());
	}

	/** A versioned interpreter such as {@code python3.11} must be recognized as a pytest launcher,
	 * or a whole-directory run slips past the linter when no command field is supplied. */
	@Test(timeout = 10000)
	public void versionedPythonModulePytestPhraseRejected() {
		assertFalse(violationsFor(
				"Run python3.11 -m pytest tools/mcp/manager to check your change.").isEmpty());
	}

	/** A versioned interpreter must also be recognized for the unittest-discover phrase. */
	@Test(timeout = 10000)
	public void versionedPythonModuleUnittestDiscoverPhraseRejected() {
		assertFalse(violationsFor(
				"Run python3.11 -m unittest discover in that directory.").isEmpty());
	}

	/** A pytest instruction naming a directory, a whole file, no target, or two node ids is broad. */
	@Test(timeout = 10000)
	public void pytestWithoutSingleNodeIdRejected() {
		assertFalse(violationsFor("Run pytest tools/mcp/manager").isEmpty());
		assertFalse(violationsFor("run python3 -m pytest tools/mcp/manager/test_server.py").isEmpty());
		assertFalse(violationsFor("Run pytest").isEmpty());
		assertFalse(violationsFor("pytest -q a.py::test_one b.py::test_two").isEmpty());
	}

	/** A pytest instruction naming one node id, or prose merely naming pytest, is accepted. */
	@Test(timeout = 10000)
	public void pytestSingleNodeIdOrProseAccepted() {
		assertTrue(violationsFor(
				"Then run python -m pytest tools/mcp/manager/test_server.py::TestFoo::test_bar").isEmpty());
		assertTrue(violationsFor(
				"Verify with `pytest test_secrets.py::test_render` before finishing.").isEmpty());
		assertTrue(violationsFor(
				"Add a pytest regression test and use explicit pytest node ids.").isEmpty());
	}

	/** A bare positional (a directory or whole file) next to a node id still runs more than one
	 * test, so it must be flagged even though exactly one token contains "::". */
	@Test(timeout = 10000)
	public void pytestBarePositionalAlongsideNodeIdRejected() {
		assertFalse(violationsFor("Run pytest tests/ test_foo.py::test_bar").isEmpty());
		assertFalse(violationsFor(
				"run python3 -m pytest test_foo.py test_bar.py::test_qux").isEmpty());
	}

	/** Prose following a single node id must not be mistaken for extra pytest arguments. */
	@Test(timeout = 10000)
	public void pytestNodeIdFollowedByProseAccepted() {
		assertTrue(violationsFor(
				"Run pytest test_foo.py::test_bar to verify the fix before finishing.").isEmpty());
	}

	/** A prompt whose last -DskipTests value is a command substitution the shell expands to
	 * false must not be exempted by an earlier literal -DskipTests=true mention. */
	@Test(timeout = 10000)
	public void dynamicSkipValueInPromptDoesNotExemptBroadMaven() {
		assertFalse(violationsFor(
				"Run mvn verify -DskipTests=true -DskipTests=$(printf false) to finish.").isEmpty());
	}

	/** A -DskipTests value built from a parameter expansion is unknown, so the prompt must fail
	 * closed rather than read the earlier literal true as the effective skip value. */
	@Test(timeout = 10000)
	public void parameterExpansionSkipValueInPromptDoesNotExemptBroadMaven() {
		assertFalse(violationsFor(
				"Run mvn verify -DskipTests=true -DskipTests=$SKIP to finish.").isEmpty());
	}

	/** A plain literal -DskipTests build instruction (even with trailing sentence punctuation)
	 * is still accepted -- the dynamic-value rule must not regress the ordinary build case. */
	@Test(timeout = 10000)
	public void literalSkipTrueBuildInstructionStillAccepted() {
		assertTrue(violationsFor("Run mvn verify -DskipTests=true.").isEmpty());
		assertTrue(violationsFor("Run mvn install -DskipTests before finishing.").isEmpty());
	}

	/** The rejection message states there is no bypass and includes the line's snippet. */
	@Test(timeout = 10000)
	public void formatRejectionListsEachViolation() {
		PromptTestInstructionLinter linter = new PromptTestInstructionLinter(
				"Please run the full test suite before merging.").lint();
		String message = linter.formatRejection();
		assertTrue(message.contains("no bypass"));
		assertTrue(message.contains("full test suite"));
	}

	/** A whole-module run phrased with "tests" before "module" is still a module suite run. */
	@Test(timeout = 10000)
	public void testsForModulePhraseRejected() {
		assertFalse(violationsFor("Run the tests for the engine/utils module.").isEmpty());
		assertFalse(violationsFor("Then run tests in the module to confirm.").isEmpty());
		assertFalse(violationsFor("Execute the relevant tests of the flowtree module.").isEmpty());
	}

	/** Naming a single test inside a module is not a module suite run. */
	@Test(timeout = 10000)
	public void singleTestInModuleAccepted() {
		assertTrue(violationsFor("Run the test in the engine/utils module named FooTest#bar.").isEmpty());
		assertTrue(violationsFor("Add tests for the new module.").isEmpty());
	}

	/** A whole-module run that names the module by its PATH instead of the literal word "module"
	 * is still a module suite run, in both word orders. */
	@Test(timeout = 10000)
	public void moduleByPathTestsPhraseRejected() {
		assertFalse(violationsFor("Run engine/utils tests after your change.").isEmpty());
		assertFalse(violationsFor("Execute the flowtree/runtime tests.").isEmpty());
		assertFalse(violationsFor("Run the tests in engine/utils to confirm.").isEmpty());
		assertFalse(violationsFor("Then run the relevant tests for flowtree/runtime.").isEmpty());
	}

	/** A module-path phrase without a run verb, or a single test named with a path node id, is not
	 * a module suite run and is accepted. */
	@Test(timeout = 10000)
	public void moduleByPathNarrowFormsAccepted() {
		assertTrue(violationsFor("The engine/utils tests are flaky; investigate.").isEmpty());
		assertTrue(violationsFor("Run the test tools/mcp/manager/test_x.py::test_y once.").isEmpty());
		assertTrue(violationsFor("Run the single test in engine/utils named FooTest#bar.").isEmpty());
	}

	/** A Maven command split across two lines is linted as one command, reported at the line
	 * the command starts on. */
	@Test(timeout = 10000)
	public void mavenCommandSplitAcrossLinesRejected() {
		List<String> violations = violationsFor("Fix the bug.\nRun mvn\nclean install -pl engine/utils");
		assertEquals(1, violations.size());
		assertTrue(violations.get(0).endsWith("> Run mvn"));
		assertFalse(violationsFor("Run mvn -pl engine/utils\nclean\ninstall").isEmpty());
	}

	/** A shell backslash continuation joins the next line onto the command. */
	@Test(timeout = 10000)
	public void backslashContinuationRejected() {
		assertFalse(violationsFor("mvn -pl engine/utils \\\n  test").isEmpty());
		assertFalse(violationsFor("pytest \\\n  tools/mcp/manager").isEmpty());
	}

	/** Continuation does not cross a blank line, and a split command that is still narrow or
	 * build-only is accepted. */
	@Test(timeout = 10000)
	public void narrowOrSeparatedMultilineCommandsAccepted() {
		assertTrue(violationsFor("Build with mvn\ninstall -DskipTests").isEmpty());
		assertTrue(violationsFor("Run mvn\n-Dtest=FooTest#bar test -pl engine/utils").isEmpty());
		assertTrue(violationsFor("We build with mvn.\n\nThen verify the fix by reading the output.")
				.isEmpty());
	}

	/** Prose that mentions a launcher without a phase and is followed by an ordinary sentence
	 * (which does not open with a flag or a lifecycle phase) is not joined into a fabricated
	 * command and is accepted. */
	@Test(timeout = 10000)
	public void proseMentioningMvnFollowedByProseAccepted() {
		assertTrue(violationsFor("We build with mvn.\nThen verify the fix by reading the output.")
				.isEmpty());
		assertTrue(violationsFor("This project uses mvn\nto package the release notes.").isEmpty());
		assertTrue(violationsFor("Check the mvn output\nand install nothing new.").isEmpty());
	}

	/** A launcher-only line continuing onto a line that opens with a flag is joined and flagged. */
	@Test(timeout = 10000)
	public void launcherContinuingOntoFlagLineRejected() {
		assertFalse(violationsFor("Run mvn\n-pl engine/utils verify").isEmpty());
	}
}
