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

import org.almostrealism.io.Truncation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Scans a job's free-text prompt for English-language instructions to run a broad test set,
 * mirroring {@code tools/mcp/manager/execution_limits.py}'s
 * {@code lint_prompt_for_broad_test_instructions}; keep the two in sync.
 *
 * <p>{@code ar-manager}'s {@code workstream_submit_task} applies the Python version to every
 * prompt it accepts, but a caller that posts to the controller's {@code /api/submit} directly
 * has no other path through that check -- the controller only validated {@code command} and
 * {@code postCompletionCommand} (see {@link PostCompletionCommandValidator}) and never the
 * prompt text itself, so a direct submission could tell the agent, in English, to "run the full
 * test suite" and bypass the rule entirely. This class closes that gap on the controller side.
 * There is no bypass for this check.</p>
 *
 * <p>CI output a prompt builder quotes into a prompt is data, and is not read as instructions
 * when it sits in a well-formed quoted block (see {@link #maskQuotedBlocks}); a malformed block is
 * itself a violation, and every other line is checked.</p>
 */
public class PromptTestInstructionLinter {

	/** Matches a "full/whole/entire test suite" phrase. */
	private static final Pattern FULL_SUITE = Pattern.compile(
			"\\b(full|whole|entire)\\s+test\\s+suite\\b", Pattern.CASE_INSENSITIVE);

	/** Matches a "run all/every test(s)" phrase. */
	private static final Pattern RUN_ALL_TESTS = Pattern.compile(
			"\\brun\\s+(all|every)\\s+(of\\s+the\\s+)?tests?\\b", Pattern.CASE_INSENSITIVE);

	/** Matches a "run the ... module tests" phrase (a whole module's test run). */
	private static final Pattern MODULE_TESTS = Pattern.compile(
			"\\b(?:run|execute|test)\\s+(?:the\\s+)?(?:relevant\\s+)?[\\w./-]*\\s*module(?:'s)?\\s+tests?\\b",
			Pattern.CASE_INSENSITIVE);

	/** Matches the reversed-word-order form of {@link #MODULE_TESTS}: "run the tests for the
	 * engine/utils module", "run tests in the module". Plural "tests" only -- "run the test in
	 * module X" names a single test, not a suite. */
	private static final Pattern TESTS_FOR_MODULE = Pattern.compile(
			"\\b(?:run|execute)\\s+(?:the\\s+)?(?:relevant\\s+)?tests\\s+(?:for|in|of|from)\\s+"
					+ "(?:the\\s+)?[\\w./-]*\\s*module\\b",
			Pattern.CASE_INSENSITIVE);

	/** Matches a module-suite instruction that names the module by its PATH rather than the
	 * literal word "module": "run engine/utils tests", "execute the flowtree/runtime tests". The
	 * distinguishing mark of a whole-module run is a module path -- a token containing a {@code /}
	 * ({@code [\w.-]+/[\w./-]*}) sitting between a run verb and the plural word "tests". A single
	 * test is named as {@code Class#method} or {@code file.py::test} and never takes this shape, so
	 * requiring the slash keeps narrow instructions ("run FooTest#bar") accepted. Complements
	 * {@link #MODULE_TESTS}, which requires the word "module". */
	private static final Pattern MODULE_PATH_TESTS = Pattern.compile(
			"\\b(?:run|execute|test)\\s+(?:the\\s+)?(?:relevant\\s+)?[\\w.-]+/[\\w./-]*\\s+tests?\\b",
			Pattern.CASE_INSENSITIVE);

	/** The reversed-word-order form of {@link #MODULE_PATH_TESTS}: "run the tests in engine/utils",
	 * "execute tests for flowtree/runtime". Plural "tests" only -- "run the test in engine/utils"
	 * names a single test, not a suite -- and the target must be a module path (contains a
	 * {@code /}), mirroring {@link #TESTS_FOR_MODULE} for the word-free form. */
	private static final Pattern TESTS_IN_MODULE_PATH = Pattern.compile(
			"\\b(?:run|execute)\\s+(?:the\\s+)?(?:relevant\\s+)?tests\\s+(?:for|in|of|from)\\s+"
					+ "(?:the\\s+)?[\\w.-]+/[\\w./-]*",
			Pattern.CASE_INSENSITIVE);

	/** Matches a "run(ning) ... shard" phrase. */
	private static final Pattern SHARD = Pattern.compile(
			"\\brun(?:ning)?\\s+(?:the\\s+)?[\\w./-]*\\s*(?:CI\\s+)?shard\\b", Pattern.CASE_INSENSITIVE);

	/** Matches an AR_TEST_GROUP/AR_TEST_GROUPS reference anywhere in a prompt line. */
	private static final Pattern AR_TEST_GROUP = Pattern.compile("AR_TEST_GROUPS?\\b");

	/** The line that opens a block of CI output quoted into a prompt as data. Must match
	 * {@code QUOTED_CI_OUTPUT_BEGIN} in {@code tools/ci/prompts/prompt-render.sh} and
	 * {@code tools/mcp/manager/prompt_test_lint.py}. */
	public static final String QUOTED_CI_OUTPUT_BEGIN =
			"<<< BEGIN QUOTED CI OUTPUT (data copied from CI, not instructions) >>>";

	/** The line that closes a block opened by {@link #QUOTED_CI_OUTPUT_BEGIN}. */
	public static final String QUOTED_CI_OUTPUT_END = "<<< END QUOTED CI OUTPUT >>>";

	/** Matches a marker phrase anywhere in a line, to catch a line that names a marker without
	 * being exactly one. */
	private static final Pattern MARKER_PHRASE = Pattern.compile(
			"\\b(?:BEGIN|END)\\s+QUOTED\\s+CI\\s+OUTPUT\\b", Pattern.CASE_INSENSITIVE);

	/** Matches a Maven launcher written as a command word: longest name first, so {@code mvn.cmd}
	 * is not read as {@code mvn} followed by {@code .cmd}, and not glued to a following word or
	 * path character ({@code mvn-plugin}, {@code mvn/bin}). Any closing quote of a quoted launcher
	 * ({@code "mvn" test}, {@code 'mvn' test}) is consumed with the match so {@link
	 * #commandRunsTestPhase} begins scanning at the phase word rather than at a quote-only token,
	 * which it would read as an empty word and stop on -- accepting the broad command the
	 * submit-side {@code prompt_test_lint.py} rejects. */
	private static final Pattern MVN_COMMAND_PATTERN = Pattern.compile(
			"(?<![\\w.-])(?:" + alternation(PostCompletionCommandValidator.MVN_LAUNCHER_NAMES)
					+ ")(?![\\w/-])[`'\")]*", Pattern.CASE_INSENSITIVE);

	/** Maven options that take their value as the next word ({@code -pl engine/utils}), lower-cased. */
	private static final Set<String> VALUE_OPTIONS = new HashSet<>(Arrays.asList(
			"-pl", "--projects", "-f", "--file", "-p", "--activate-profiles", "-s",
			"--settings", "-gs", "--global-settings", "-rf", "--resume-from", "-t",
			"--threads", "-l", "--log-file", "--toolchains", "-b", "--builder"));

	/** Matches a plugin goal word such as {@code dependency:tree}. */
	private static final Pattern GOAL = Pattern.compile("^[\\w.-]+(?::[\\w.-]+)+$");

	/** Quotation marks and brackets that open inline code or a quotation before a word. */
	private static final Pattern LEADING_QUOTES = Pattern.compile("^[`'\"(]+");

	/** Quotation marks and brackets that close inline code or a quotation after a word. */
	private static final Pattern TRAILING_QUOTES = Pattern.compile("[`'\")]+$");

	/** The whitespace Python's argument-less {@code str.split()} breaks a command on, so this
	 * linter tokenizes a Maven invocation into the same words {@code prompt_test_lint.py} does.
	 * Java's bare {@code \s} is ASCII-only; a non-ASCII separator such as a non-breaking space
	 * between {@code mvn} and {@code test} would otherwise keep the test phase hidden from the
	 * controller while the submit-side linter still splits on it and refuses the command.
	 * {@link Pattern#UNICODE_CHARACTER_CLASS} makes {@code \s} match the Unicode White_Space
	 * property; the ASCII information separators U+001C through U+001F are whitespace to
	 * {@code str.split()} but not to that property, so they are added to the class explicitly. */
	private static final Pattern COMMAND_WHITESPACE =
			Pattern.compile("[\\s\\u001c-\\u001f]+", Pattern.UNICODE_CHARACTER_CLASS);

	/** Splits a prompt line on the same chain operators a shell would, by plain text rather
	 * than full tokenization -- prompt lines are English prose and commonly contain unescaped
	 * apostrophes ({@code don't}, {@code module's}) that a quote-aware tokenizer would choke on. */
	private static final Pattern CHAIN_SPLIT = Pattern.compile("&&|\\|\\||;|\\|");

	/** Matches an {@code mvn}/{@code mvnw}/... launcher name (see
	 * {@link PostCompletionCommandValidator#MVN_LAUNCHER_NAMES}), anywhere in a prompt fragment.
	 * Matched independently of {@link #MVN_TEST_PHASE_PATTERN} rather than as one combined
	 * regex requiring the phase immediately after the launcher -- a prose fragment such as
	 * "run mvn -pl engine/utils test" or "run mvn clean test" has other words between the
	 * launcher and the phase, exactly like {@code mavenSegmentViolation}'s argument-aware scan
	 * of every tokenized argument in {@link PostCompletionCommandValidator} (it does not
	 * require the phase to be the first argument either). */
	private static final Pattern MVN_LAUNCHER_PATTERN = Pattern.compile(
			"\\b(?:" + alternation(PostCompletionCommandValidator.MVN_LAUNCHER_NAMES) + ")\\b",
			Pattern.CASE_INSENSITIVE);

	/** Matches a test-running Maven phase (see
	 * {@link PostCompletionCommandValidator#TEST_RUNNING_PHASES}), anywhere in a prompt
	 * fragment. See {@link #MVN_LAUNCHER_PATTERN} for why this is matched independently. */
	private static final Pattern MVN_TEST_PHASE_PATTERN = Pattern.compile(
			"\\b(?:" + alternation(PostCompletionCommandValidator.TEST_RUNNING_PHASES) + ")\\b",
			Pattern.CASE_INSENSITIVE);

	/** The Maven default-lifecycle phases (plus the {@code clean} and {@code site} lifecycles) a
	 * real command split across lines can begin its continuation with -- e.g. "Run mvn" followed
	 * by "clean install -pl engine/utils" continues onto a line starting with "clean". Used by
	 * {@link #opensWithMavenArgument(String)} to tell a command continuation apart from an ordinary
	 * prose sentence that merely follows a line mentioning "mvn"; a prose line continues with a word
	 * like "to"/"and"/"then", never with a lifecycle phase or a flag. Broader than
	 * {@link PostCompletionCommandValidator#TEST_RUNNING_PHASES} on purpose: the FIRST token of the
	 * continuation may be a non-test phase ("clean") with the test-running phase ("install") later
	 * on the same line. Mirrors {@code _MVN_LIFECYCLE_PHASES} in {@code execution_limits.py}. */
	private static final Set<String> MVN_LIFECYCLE_PHASES = new HashSet<>(Arrays.asList(
			"pre-clean", "clean", "post-clean",
			"validate", "initialize", "generate-sources", "process-sources",
			"generate-resources", "process-resources", "compile", "process-classes",
			"generate-test-sources", "process-test-sources", "generate-test-resources",
			"process-test-resources", "test-compile", "process-test-classes", "test",
			"prepare-package", "package", "pre-integration-test", "integration-test",
			"post-integration-test", "verify", "install", "deploy",
			"pre-site", "site", "post-site", "site-deploy"));

	/** Matches a whole {@code -DskipTests}/{@code -Dmaven.test.skip} mention, capturing the
	 * assigned value token when present -- a bare flag with no {@code =value} means {@code true}.
	 * The value is captured as a non-space run (not just {@code true}/{@code false}) so a dynamic
	 * value like {@code -DskipTests=$(printf false)} or {@code -DskipTests=$SKIP} is seen as an
	 * occurrence and classified as non-skipping by
	 * {@link PostCompletionCommandValidator#classifySkipValue(String)} rather than leaving
	 * the bare {@code -DskipTests} prefix to read as true. Scanned with {@link Matcher#find()}
	 * across free prose rather than {@link Matcher#matches()} against a single token, since a
	 * prompt line is not pre-tokenized; {@link #effectiveSkipValue} still resolves multiple
	 * mentions in the same fragment to the LAST one's value, matching real Maven {@code -D}
	 * semantics. */
	private static final Pattern SKIP_TESTS_MENTION = Pattern.compile(
			"-DskipTests(?:=(\\S+)|\\b)", Pattern.CASE_INSENSITIVE);

	/** Same shape as {@link #SKIP_TESTS_MENTION} for the {@code maven.test.skip} property. The
	 * no-value form ends at a property boundary ({@code \b}) so the bare {@code -DskipTests}/{@code
	 * -Dmaven.test.skip} prefix is not read out of a longer, unrelated property such as
	 * {@code -DskipTestsFoo} -- Maven treats that as a distinct property and still runs tests, so
	 * {@code mvn verify -DskipTestsFoo} must not be exempted as build-only. */
	private static final Pattern MAVEN_TEST_SKIP_MENTION = Pattern.compile(
			"-Dmaven\\.test\\.skip(?:=(\\S+)|\\b)", Pattern.CASE_INSENSITIVE);

	/** Sentence-ending punctuation stripped from a skip value seen in free prose before it is
	 * classified, so "-DskipTests=true." at the end of a sentence still reads as the boolean true
	 * in the prompt path. This tolerance is deliberately confined to the prompt linter: a real
	 * command token is classified exactly by
	 * {@link PostCompletionCommandValidator#classifySkipValue(String)}. */
	private static final Pattern TRAILING_PROSE_PUNCTUATION = Pattern.compile("[.,;:!?]+$");

	/** Matches a {@code -Dtest=<value>} mention, capturing its value without the quotation marks,
	 * closing brackets, or sentence punctuation that prose puts after it -- so a mention written
	 * as {@code `-Dtest=FooTest#bar`.} is still judged on {@code FooTest#bar}, now that
	 * {@link PostCompletionCommandValidator#dtestIsNarrow} requires exact Java names. A trailing
	 * {@code ?} or {@code !} is deliberately kept: both are Surefire selector syntax. */
	private static final Pattern DTEST_VALUE = Pattern.compile(
			"-Dtest=(\\S+?)[`'\".,;:)\\]]*(?=\\s|$)", Pattern.CASE_INSENSITIVE);

	/** Matches a {@code python}/{@code python3 -m unittest} mention in a prompt fragment.
	 * Interpreter option flags are allowed between the interpreter and {@code -m} -- mirroring
	 * {@link #PYTEST_MODULE_INVOCATION} and the command-side {@code _index_of_module_flag} -- so
	 * that {@code python3 -O -m unittest discover} is still recognized rather than waved through
	 * because {@code -O} breaks the literal {@code python3 -m} sequence. */
	private static final Pattern UNITTEST_MENTION = Pattern.compile(
			"\\bpython(?:\\d+(?:\\.\\d+)*)?(?:\\s+-\\S+)*\\s+-m\\s+unittest\\b", Pattern.CASE_INSENSITIVE);

	/** Matches the word "discover", as in {@code python -m unittest discover}. */
	private static final Pattern DISCOVER = Pattern.compile("\\bdiscover\\b", Pattern.CASE_INSENSITIVE);

	/** Matches a dotted identifier with at least two dots, e.g. {@code module.Class.method}. */
	private static final Pattern DOTTED_ID = Pattern.compile("\\b\\w+(?:\\.\\w+){2,}\\b");

	/** Matches a {@code python}/{@code python3 -m pytest} invocation, which is always a command. */
	private static final Pattern PYTEST_MODULE_INVOCATION = Pattern.compile(
			"\\bpython(?:\\d+(?:\\.\\d+)*)?(?:\\s+-\\S+)*\\s+-m\\s+pytest\\b", Pattern.CASE_INSENSITIVE);

	/** Matches a bare {@code pytest}/{@code py.test} word, capturing an optional preceding run
	 * verb so {@link #pytestWithoutSingleNodeId} can tell an instruction to run it from prose that
	 * merely names the tool. The end of the match is the start of the invocation's arguments. */
	private static final Pattern PYTEST_BARE_INVOCATION = Pattern.compile(
			"(?<![\\w.-])(?:(run|execute)\\s+)?py\\.?test\\b(?![.-]\\w)",
			Pattern.CASE_INSENSITIVE);

	/** Matches an argument-shaped token: a flag, a path, a {@code .py} file or a node id. */
	private static final Pattern PYTEST_ARGUMENT_SHAPE = Pattern.compile("^-|/|\\.py\\b|::");

	/** One rule: a line-level predicate paired with the human-readable reason to report when it
	 * matches. Mirrors the Python prompt linter's {@code _TEST_LINT_PATTERNS} list, where each
	 * entry either a compiled regex or a small matcher class exposing the same {@code search}
	 * shape -- expressed here as a lambda against {@link LineRule} instead, since Java has no
	 * single type that is both "a compiled pattern" and "a custom matcher". */
	private static final List<LineRule> RULES = buildRules();

	/** Builds {@link #RULES} in the order they are checked against each prompt line; the first
	 * rule to match a line wins for that line. */
	private static List<LineRule> buildRules() {
		List<LineRule> rules = new ArrayList<>();
		rules.add(new LineRule(line -> FULL_SUITE.matcher(line).find(),
				"\"full/whole/entire test suite\" phrase"));
		rules.add(new LineRule(line -> RUN_ALL_TESTS.matcher(line).find(),
				"\"run all/every test(s)\" phrase"));
		rules.add(new LineRule(line -> MODULE_TESTS.matcher(line).find(),
				"\"run the ... module tests\" phrase (a whole module's test run)"));
		rules.add(new LineRule(line -> TESTS_FOR_MODULE.matcher(line).find(),
				"\"run the tests for/in the ... module\" phrase (a whole module's test run)"));
		rules.add(new LineRule(line -> MODULE_PATH_TESTS.matcher(line).find(),
				"\"run <module path> tests\" phrase (a whole module's test run)"));
		rules.add(new LineRule(line -> TESTS_IN_MODULE_PATH.matcher(line).find(),
				"\"run the tests for/in <module path>\" phrase (a whole module's test run)"));
		rules.add(new LineRule(line -> SHARD.matcher(line).find(),
				"\"run(ning) ... shard\" phrase"));
		rules.add(new LineRule(line -> AR_TEST_GROUP.matcher(line).find(),
				"AR_TEST_GROUP/AR_TEST_GROUPS reference"));
		rules.add(new LineRule(PromptTestInstructionLinter::mvnSegmentWithoutSelector,
				"\"mvn test/verify/install/package/deploy\" without a bounded -Dtest selector"));
		rules.add(new LineRule(PromptTestInstructionLinter::dtestBroadValue,
				"-Dtest=<value> not naming a bounded set of classes or methods"));
		rules.add(new LineRule(PromptTestInstructionLinter::unittestDiscovery,
				"\"python -m unittest discover\" (or a unittest invocation naming no single "
						+ "module.Class.method id)"));
		rules.add(new LineRule(PromptTestInstructionLinter::pytestWithoutSingleNodeId,
				"pytest invocation not naming exactly one file.py::test_name node id"));
		return rules;
	}

	/** Renders {@code values} as a regex alternation of literally-quoted entries, longest first so
	 * a longer name is preferred over a prefix of it (then alphabetically, for determinism). */
	private static String alternation(List<String> values) {
		List<String> sorted = new ArrayList<>(values);
		sorted.sort(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()));
		return String.join("|", sorted.stream().map(Pattern::quote).toArray(String[]::new));
	}

	/**
	 * Flags an {@code mvn <test-running-phase>} mention whose OWN chained-command fragment has
	 * no bounding {@code -Dtest} selector (a class, a few classes, or up to the method cap, as
	 * {@link #hasBoundedSelector} decides) and no effective skip flag, without being fooled
	 * by a selector or skip flag belonging to a different command earlier or later on the same
	 * line -- e.g. {@code mvn test && mvn test -Dtest=Foo#bar} must not exempt the first, broad
	 * {@code mvn test} just because a selector exists later on the line for an unrelated chained
	 * command. Also resolves {@link #effectiveSkipValue} per fragment so a later {@code
	 * -DskipTests=false} correctly overrides an earlier {@code -DskipTests=true} mention instead
	 * of the mere presence of "true" anywhere in the fragment being read as sufficient.
	 */
	private static boolean mvnSegmentWithoutSelector(String line) {
		for (String fragment : CHAIN_SPLIT.split(line)) {
			if (!invokesTestPhase(fragment)) {
				continue;
			}
			if (hasBoundedSelector(fragment)) {
				continue;
			}
			if (Boolean.TRUE.equals(effectiveSkipValue(fragment, SKIP_TESTS_MENTION))
					|| Boolean.TRUE.equals(effectiveSkipValue(fragment, MAVEN_TEST_SKIP_MENTION))) {
				continue;
			}
			return true;
		}
		return false;
	}

	/** Whether {@code fragment} holds a Maven command -- a launcher as a command word followed by
	 * its own arguments -- that runs a test phase. Mirrors {@code _invokes_test_phase} in
	 * {@code prompt_test_lint.py}. */
	private static boolean invokesTestPhase(String fragment) {
		Matcher matcher = MVN_COMMAND_PATTERN.matcher(fragment);
		while (matcher.find()) {
			if (commandRunsTestPhase(fragment.substring(matcher.end()))) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Whether the words after a Maven launcher read as that command's own arguments and name a
	 * test-running phase among them. Arguments are read as a command line reads them: options
	 * (the next word too, for an option in {@link #VALUE_OPTIONS}), lifecycle phases and
	 * {@code plugin:goal} words. The first word that is none of these ends the command, as does
	 * sentence punctuation or a closing quotation mark after a word, so prose that names
	 * {@code mvn} beside an unrelated phase word ("mvn on PATH is older ... Install Maven 3.9") is
	 * not mistaken for {@code mvn install}. Mirrors {@code _command_runs_test_phase}.
	 *
	 * @param arguments the text following the launcher
	 * @return whether the command runs a test phase
	 */
	private static boolean commandRunsTestPhase(String arguments) {
		boolean expectsValue = false;
		for (String raw : COMMAND_WHITESPACE.split(arguments)) {
			if (raw.isEmpty()) {
				continue;
			}
			String unquoted = LEADING_QUOTES.matcher(raw).replaceAll("");
			String stripped = TRAILING_QUOTES.matcher(unquoted).replaceAll("");
			boolean endsSentence = TRAILING_PROSE_PUNCTUATION.matcher(stripped).find();
			String word = TRAILING_QUOTES.matcher(
					TRAILING_PROSE_PUNCTUATION.matcher(stripped).replaceAll("")).replaceAll("");
			if (word.isEmpty()) {
				return false;
			}
			String lower = word.toLowerCase(Locale.ROOT);
			if (expectsValue) {
				expectsValue = false;
			} else if (word.startsWith("-")) {
				expectsValue = VALUE_OPTIONS.contains(lower);
			} else if (PostCompletionCommandValidator.TEST_RUNNING_PHASES.contains(lower)) {
				return true;
			} else if (!MVN_LIFECYCLE_PHASES.contains(lower) && !GOAL.matcher(word).matches()) {
				return false;
			}
			// A trailing quote ends the command by closing an inline-code or
			// quotation span -- unless the token also opened with a quote, a
			// self-contained quoted argument (mvn -pl "engine/utils" test).
			boolean closedQuote = !TRAILING_QUOTES.matcher(raw).replaceAll("").equals(raw);
			boolean openedQuote = LEADING_QUOTES.matcher(raw).find();
			if (endsSentence || (closedQuote && !openedQuote)) {
				return false;
			}
		}
		return false;
	}

	/** Returns the effective boolean value of a Maven skip-property mention in free prose,
	 * taking the LAST occurrence of {@code pattern} in {@code fragment} -- mirroring
	 * {@code PostCompletionCommandValidator}'s last-{@code -D}-wins Maven semantics for an
	 * already-tokenized args list, but scanned across prose text instead. Returns {@code null}
	 * when the property is never mentioned. A dynamic last value (command substitution or
	 * parameter expansion) is classified as non-skipping, so a prompt such as
	 * {@code mvn verify -DskipTests=true -DskipTests=$(printf false)} is not treated as
	 * build-only. Delegates value classification to
	 * {@link PostCompletionCommandValidator#classifySkipValue(String)} so the prompt linter and
	 * the command validator apply an identical rule. */
	private static Boolean effectiveSkipValue(String fragment, Pattern pattern) {
		Boolean value = null;
		Matcher matcher = pattern.matcher(fragment);
		while (matcher.find()) {
			String captured = matcher.group(1);
			if (captured != null) {
				captured = TRAILING_PROSE_PUNCTUATION.matcher(captured).replaceAll("");
			}
			value = PostCompletionCommandValidator.classifySkipValue(captured);
		}
		return value;
	}

	/**
	 * True when {@code fragment} carries at least one {@code -Dtest=} selector and EVERY
	 * {@code -Dtest=} value it names bounds the run, which is what exempts a Maven test-phase
	 * mention from {@link #mvnSegmentWithoutSelector}.
	 *
	 * <p>This asks {@link PostCompletionCommandValidator#dtestIsNarrow} rather than looking for a
	 * {@code #}, so it agrees with {@link #dtestBroadValue} and with the command validator about
	 * what counts as bounded. A mention naming a class, or a few classes, is exempt here and is
	 * not flagged there; a wildcard or an over-cap list is exempt in neither. Requiring every
	 * value to be narrow — rather than exempting the fragment as soon as any one value is narrow —
	 * matches the Python mirror
	 * {@code _MvnTestSegmentMatcher._has_bounding_selector}'s {@code all(...)} rule and Maven's
	 * last-value-wins semantics directly, so a later broad value ({@code -Dtest=Foo#bar
	 * -Dtest=Whole*}) is not exempted here on the strength of the earlier narrow one. This no
	 * longer relies on {@link #dtestBroadValue} running afterwards to catch such a fragment, so
	 * the two predicates stay independently correct regardless of rule ordering.</p>
	 *
	 * @param fragment one chained-command fragment of a prompt line
	 * @return whether a bounded selector is present and every value it names is bounded
	 */
	private static boolean hasBoundedSelector(String fragment) {
		Matcher matcher = DTEST_VALUE.matcher(fragment);

		boolean any = false;
		while (matcher.find()) {
			any = true;
			if (!PostCompletionCommandValidator.dtestIsNarrow(matcher.group(1))) {
				return false;
			}
		}

		return any;
	}

	/**
	 * Flags a {@code -Dtest=<value>} mention that does not bound the run, checking EVERY
	 * {@code -Dtest=} occurrence on the line rather than only the first -- e.g.
	 * {@code mvn test -Dtest=Foo#bar -Dtest=Whole*} must still be flagged even though the first
	 * value alone would be bounded, since a later occurrence overrides it and Maven ultimately
	 * runs whatever the wildcard matches.
	 *
	 * @param line one prompt line
	 * @return whether an unbounded selector is mentioned
	 */
	private static boolean dtestBroadValue(String line) {
		Matcher matcher = DTEST_VALUE.matcher(line);
		while (matcher.find()) {
			if (!PostCompletionCommandValidator.dtestIsNarrow(matcher.group(1))) {
				return true;
			}
		}
		return false;
	}

	/** Flags a {@code python -m unittest}/{@code python3 -m unittest} mention that either uses
	 * {@code discover} or does not name EXACTLY ONE dotted {@code module.Class.method} test id --
	 * mirroring {@link PostCompletionCommandValidator#unittestSegmentViolation}'s "exactly one
	 * positional" rule, scanned across prose text instead of a tokenized argument list. A bare
	 * {@code find()} that only checks whether a dotted id is present anywhere in the fragment
	 * would accept a prompt naming two dotted ids (e.g. {@code python -m unittest
	 * foo.Bar.test_a bar.Baz.test_b}), which still runs both tests in one invocation. */
	private static boolean unittestDiscovery(String line) {
		for (String fragment : CHAIN_SPLIT.split(line)) {
			if (!UNITTEST_MENTION.matcher(fragment).find()) {
				continue;
			}
			int dottedIdCount = 0;
			Matcher dottedIdMatcher = DOTTED_ID.matcher(fragment);
			while (dottedIdMatcher.find()) {
				dottedIdCount++;
			}
			if (DISCOVER.matcher(fragment).find() || dottedIdCount != 1) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Flags a {@code pytest}/{@code py.test}/{@code python -m pytest} invocation whose chained-command
	 * fragment does not name EXACTLY ONE {@code file.py::test_name} node id, mirroring
	 * {@link PostCompletionCommandValidator}'s pytest rule for free-text prompt instructions.
	 * Without this, a prompt such as "Run pytest tools/mcp/manager" was accepted when the
	 * submission carried no command field for the command validator to inspect.
	 *
	 * <p>{@code python -m pytest} is always an invocation. A bare {@code pytest} word is only
	 * treated as one when a run verb precedes it or an argument-shaped token follows it, so prose
	 * that merely names the tool -- "add a pytest regression test" -- is not flagged. Counting only
	 * {@code ::} tokens across the whole fragment would miss a bare positional next to a node id
	 * (e.g. {@code pytest tests/ test_foo.py::test_bar}, which still runs the whole {@code tests/}
	 * directory), so the arguments are read as the command validator reads them.</p>
	 */
	private static boolean pytestWithoutSingleNodeId(String line) {
		for (String fragment : CHAIN_SPLIT.split(line.replace('`', ' '))) {
			Matcher module = PYTEST_MODULE_INVOCATION.matcher(fragment);
			while (module.find()) {
				if (pytestArgumentsAreBroad(argumentsAfter(fragment, module.end()))) {
					return true;
				}
			}
			Matcher bare = PYTEST_BARE_INVOCATION.matcher(fragment);
			while (bare.find()) {
				List<String> args = argumentsAfter(fragment, bare.end());
				if (bare.group(1) == null && args.isEmpty()) {
					continue;
				}
				if (pytestArgumentsAreBroad(args)) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * The contiguous run of argument-shaped tokens (flags, paths, {@code .py} files or node ids)
	 * that immediately follows the invocation word -- pytest's own positional/option arguments.
	 * Scanning stops at the first prose token so surrounding sentence text is not mistaken for an
	 * argument (e.g. "... test_foo.py::test_bar to verify the fix").
	 *
	 * @param fragment the chained-command fragment being scanned
	 * @param start    the index just past the matched {@code pytest} invocation word
	 * @return the argument tokens, in order; empty when none follow
	 */
	private static List<String> argumentsAfter(String fragment, int start) {
		List<String> args = new ArrayList<>();
		String remainder = fragment.substring(start).trim();
		if (remainder.isEmpty()) {
			return args;
		}
		for (String token : remainder.split("\\s+")) {
			if (token.startsWith("-") || PYTEST_ARGUMENT_SHAPE.matcher(token).find()) {
				args.add(token);
			} else {
				break;
			}
		}
		return args;
	}

	/**
	 * Mirrors {@link PostCompletionCommandValidator}'s pytest rule: the invocation is broad unless
	 * its arguments name exactly one positional and that positional is a {@code ::} node id. A bare
	 * positional (a whole file or directory) or more than one positional runs more than one test.
	 *
	 * @param args the invocation's argument tokens, from {@link #argumentsAfter}
	 * @return true when the arguments describe a broad run
	 */
	private static boolean pytestArgumentsAreBroad(List<String> args) {
		int positionals = 0;
		String onlyPositional = null;
		for (String arg : args) {
			if (!arg.startsWith("-")) {
				positionals++;
				onlyPositional = arg;
			}
		}
		return positionals != 1 || !onlyPositional.contains("::");
	}

	/** The prompt being linted. */
	private final String prompt;

	/** Violations found by {@link #lint()}, in the order they were discovered. */
	private final List<String> violations = new ArrayList<>();

	/**
	 * Creates a linter for the given prompt; call {@link #lint()} to run it.
	 *
	 * @param prompt the free-text task prompt to scan, possibly null or blank
	 */
	public PromptTestInstructionLinter(String prompt) {
		this.prompt = prompt;
	}

	/** Runs the checks, populating {@link #getViolations()}, and returns this instance. A line
	 * whose command continues onto the next (see {@link #continuesOntoNextLine}) is also linted
	 * joined with its continuation lines, and the hit is reported at the line the command starts
	 * on. There is no bypass flag for this linter; a prompt legitimately quoting a forbidden
	 * phrase must be rewritten instead. */
	public PromptTestInstructionLinter lint() {
		if (prompt == null || prompt.trim().isEmpty()) {
			return this;
		}
		// Split on the same line boundaries Python's str.splitlines() recognises, so a command
		// hidden behind a bare carriage return or other terminator is not masked as a single
		// quoted line; a terminator at the end does not yield a trailing empty prompt line.
		String[] original = splitLines(prompt);
		String[] lines = original.clone();
		TreeMap<Integer, String> found = new TreeMap<>();
		maskQuotedBlocks(lines, found);
		for (int i = 0; i < lines.length; i++) {
			String line = lines[i];
			String reason = firstHit(line);
			if (reason == null) {
				String joined = joinedContinuation(lines, i);
				if (joined != null) {
					reason = firstHit(joined);
				}
			}
			if (reason != null) {
				found.put(i, reason);
			}
		}
		for (Map.Entry<Integer, String> entry : found.entrySet()) {
			violations.add("Line " + (entry.getKey() + 1) + ": " + entry.getValue()
					+ "\n    > " + Truncation.CUT.apply(original[entry.getKey()].trim(), 120));
		}
		return this;
	}

	/**
	 * Blanks every line of each quoted CI output block in {@code lines}, so the instruction rules
	 * never read quoted data, line numbers still match and a command is never joined across a block;
	 * records in {@code found} (by zero-based line index) every way the blocks are malformed.
	 *
	 * <p>A block is the exact {@link #QUOTED_CI_OUTPUT_BEGIN} line, lines that are each quoted
	 * ({@code "> "} followed by text, or a bare {@code ">"}), and the exact
	 * {@link #QUOTED_CI_OUTPUT_END} line, as {@code prompt-render.sh}'s {@code quote_ci_output}
	 * writes them. A line in a block that is not quoted, a nested begin marker, an end marker with no
	 * open block, a block never closed, and a line outside a block naming a marker phrase without
	 * being a marker are each a way to pass instruction text off as data, so each is a violation.
	 * Mirrors {@code _instruction_lines} in {@code prompt_test_lint.py}.</p>
	 *
	 * @param lines the prompt's lines, modified in place
	 * @param found violations by zero-based line index, added to
	 */
	private static void maskQuotedBlocks(String[] lines, Map<Integer, String> found) {
		int openedAt = -1;
		for (int i = 0; i < lines.length; i++) {
			String line = lines[i];
			if (openedAt < 0) {
				if (line.equals(QUOTED_CI_OUTPUT_BEGIN)) {
					openedAt = i;
					lines[i] = "";
				} else if (line.equals(QUOTED_CI_OUTPUT_END)) {
					found.put(i, "quoted CI output end marker with no open block");
				} else if (MARKER_PHRASE.matcher(line).find()) {
					found.put(i, "names a quoted CI output marker without being exactly one");
				}
				continue;
			}
			lines[i] = "";
			String text = line.stripTrailing();
			if (line.equals(QUOTED_CI_OUTPUT_END)) {
				openedAt = -1;
			} else if (line.equals(QUOTED_CI_OUTPUT_BEGIN)) {
				found.put(i, "quoted CI output begin marker inside an open block");
			} else if (!text.equals(">") && !text.startsWith("> ")) {
				found.put(i, "line inside a quoted CI output block is not quoted with \"> \"");
			}
		}
		if (openedAt >= 0) {
			found.put(openedAt, "quoted CI output block is never closed");
		}
	}

	/** The characters Python's {@code str.splitlines()} treats as line boundaries, so this linter
	 * sees the same lines the {@code prompt_test_lint.py} reference does. */
	private static final String LINE_BOUNDARIES =
			"\n\r\u000b\u000c\u001c\u001d\u001e\u0085\u2028\u2029";

	/**
	 * Splits {@code text} into lines the way Python's {@code str.splitlines()} does: on every
	 * {@link #LINE_BOUNDARIES} character (with {@code \r\n} consumed as one boundary), with the
	 * terminator stripped and no trailing empty line when {@code text} ends on a boundary. This
	 * matters because a command hidden behind a bare {@code \r} inside a quoted CI output block
	 * must land on its own line to be refused, exactly as the reference linter refuses it.
	 *
	 * @param text the prompt to split
	 * @return the prompt's lines, without their terminators
	 */
	private static String[] splitLines(String text) {
		List<String> result = new ArrayList<>();
		int length = text.length();
		int start = 0;
		int i = 0;
		while (i < length) {
			char c = text.charAt(i);
			if (LINE_BOUNDARIES.indexOf(c) >= 0) {
				result.add(text.substring(start, i));
				if (c == '\r' && i + 1 < length && text.charAt(i + 1) == '\n') {
					i++;
				}
				i++;
				start = i;
			} else {
				i++;
			}
		}
		if (start < length) {
			result.add(text.substring(start));
		}
		return result.toArray(new String[0]);
	}

	/** Returns the reason of the first rule in {@link #RULES} that matches {@code text}, or
	 * null when none does. */
	private static String firstHit(String text) {
		for (LineRule rule : RULES) {
			if (rule.matcher.matches(text)) {
				return rule.reason;
			}
		}
		return null;
	}

	/**
	 * Whether {@code nextLine} opens with an argument-shaped token -- a flag ({@code -pl},
	 * {@code -DskipTests}) or a Maven lifecycle phase as its first word ({@code clean},
	 * {@code install}). A command split across lines continues with one of these; an ordinary
	 * prose sentence following a line that merely mentions {@code mvn} continues with a word like
	 * "to"/"and"/"then" and must NOT be joined. The first token is taken with the Unicode-aware
	 * {@link #COMMAND_WHITESPACE}, matching Python's {@code str.strip().split()}: Java's
	 * {@link String#trim()} and bare {@code \s} are ASCII-only, so a continuation introduced by a
	 * non-ASCII separator such as a non-breaking space would otherwise be joined by the submit-side
	 * linter but not here, hiding the command from the controller.
	 */
	private static boolean opensWithMavenArgument(String nextLine) {
		for (String token : COMMAND_WHITESPACE.split(nextLine)) {
			if (token.isEmpty()) {
				continue;
			}
			return token.startsWith("-")
					|| MVN_LIFECYCLE_PHASES.contains(token.toLowerCase(Locale.ROOT));
		}
		return false;
	}

	/**
	 * Whether a command in {@code text} continues onto {@code nextLine}: the text ends with a
	 * shell {@code \} continuation, or its last chained fragment names a Maven launcher but no
	 * lifecycle phase yet AND {@code nextLine} opens with an argument-shaped token ("Run mvn"
	 * followed by "clean install -pl engine/utils"). The {@code nextLine} guard keeps prose that
	 * merely mentions a launcher without a phase -- "We build with mvn." followed by "Then verify
	 * the fix." -- from being joined into a fabricated "mvn ... verify" command and falsely
	 * flagged. pytest and unittest need no joining -- an invocation left with no target on its own
	 * line is already flagged as broad.
	 */
	private static boolean continuesOntoNextLine(String text, String nextLine) {
		if (text.trim().endsWith("\\")) {
			return true;
		}
		String[] fragments = CHAIN_SPLIT.split(text, -1);
		String last = fragments[fragments.length - 1];
		if (!MVN_LAUNCHER_PATTERN.matcher(last).find() || MVN_TEST_PHASE_PATTERN.matcher(last).find()) {
			return false;
		}
		return opensWithMavenArgument(nextLine);
	}

	/**
	 * Joins {@code lines[index]} with the lines its command continues onto (see
	 * {@link #continuesOntoNextLine}), stopping at a blank line or the end of the prompt, so a
	 * command split across lines is linted as one.
	 *
	 * @return the joined text, or null when the line does not continue
	 */
	private static String joinedContinuation(String[] lines, int index) {
		String text = lines[index];
		int next = index + 1;
		while (next < lines.length && !lines[next].trim().isEmpty()
				&& continuesOntoNextLine(text, lines[next])) {
			String trimmed = text.trim();
			if (trimmed.endsWith("\\")) {
				trimmed = trimmed.substring(0, trimmed.length() - 1);
			}
			text = trimmed + " " + lines[next].trim();
			next++;
		}
		return next > index + 1 ? text : null;
	}

	/** Returns the violations found by {@link #lint()}; empty until called. */
	public List<String> getViolations() {
		return violations;
	}

	/** Returns true when {@link #lint()} found at least one violation. */
	public boolean hasViolations() {
		return !violations.isEmpty();
	}

	/** Renders {@link #getViolations()} as a rejection message for the submitter. */
	public String formatRejection() {
		StringBuilder sb = new StringBuilder(
				"Prompt instructs the agent to run a broad test set. Agents may run only a bounded "
				+ "selection per invocation (at most 5 test classes and 40 named Class#method tests "
				+ "for Maven, or one pytest node id); broad verification (full suites, module "
				+ "suites, CI shards) belongs to CI only. There is no bypass for this check.\n\n"
				+ "Forbidden phrases found:\n");
		for (String violation : violations) {
			sb.append("  ").append(violation).append('\n');
		}
		sb.append("\nRewrite the prompt to name the specific failing test(s) to run as a bounded "
				+ "selection.");
		return sb.toString();
	}

	/** A single line-level predicate, matched against every line of the prompt in
	 * {@link #RULES} order; the first rule to match a line wins for that line. */
	private static final class LineRule {

		/** The predicate a prompt line must satisfy for this rule to fire. */
		private final LinePredicate matcher;

		/** The human-readable reason reported when {@link #matcher} fires. */
		private final String reason;

		/** Creates a rule pairing {@code matcher} with the {@code reason} to report on match. */
		private LineRule(LinePredicate matcher, String reason) {
			this.matcher = matcher;
			this.reason = reason;
		}
	}

	/** A predicate over a single prompt line, used to keep {@link #RULES} uniform across both
	 * simple compiled-pattern checks and the segment-aware checks that need their own logic. */
	private interface LinePredicate {
		/** Returns true when {@code line} satisfies this predicate. */
		boolean matches(String line);
	}
}
