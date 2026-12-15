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

package org.almostrealism.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Detects host-side Java math in main source trees.
 *
 * <p>Java is the orchestration language of this project, not the execution language:
 * numeric work is described as {@code CollectionProducer} graphs that compile to a
 * kernel, never computed in host Java. This detector reports three shapes of host math
 * in every {@code src/main/java} tree:</p>
 * <ul>
 *   <li>{@link #VECTOR_RULE} — a call to the deprecated host arithmetic of {@code Vector}:
 *       {@code addTo}, {@code subtractFrom}, {@code multiplyBy} or {@code divideBy} on any
 *       receiver (no Producer declares these names); {@code dotProduct}/{@code crossProduct}
 *       with one argument on a receiver (the Producer forms take both operands); and
 *       {@code add}, {@code subtract}, {@code multiply}, {@code divide}, {@code minus} or
 *       {@code normalize} on a receiver known to be a {@code Vector} — a name the file
 *       declares with that type, a {@code new Vector(...)}, or a static {@code Vector}
 *       factory. Those names are also the Producer API, so a receiver of unknown type is
 *       not judged.</li>
 *   <li>{@link #COMPONENT_RULE} — arithmetic ({@code + - * / %}, a compound assignment or a
 *       negation) on a {@code getX()}/{@code getY()}/{@code getZ()} result. A {@code +}
 *       beside a string literal is concatenation, and a receiver named like an input event
 *       ({@code e}, {@code evt}, {@code event}, {@code ...Event}) holds pixel coordinates,
 *       so neither is judged.</li>
 *   <li>{@link #FUNC_RULE} — {@code .evaluate(} inside the arguments of a {@code func(}
 *       call, which hides host computation inside something that looks like a Producer.
 *       A {@code func} lambda is never a pipeline boundary, so nothing is exempt.</li>
 * </ul>
 *
 * <p>{@code Vector.java}, which defines the deprecated methods, is exempt. Violations that
 * existed when this detector was introduced are grandfathered in {@link #BASELINE_RESOURCE},
 * a ledger that may only shrink; anything else fails the build. The PreToolUse hook
 * {@code .claude/hooks/block-host-math.sh} applies the same rules to the lines an agent's
 * edit adds, so the violation is refused before it is written; this detector is the
 * backstop for every other route a change can take.</p>
 *
 * @see ViolationBaseline
 * @see ProducerPatternDetector
 */
public class HostMathDetector extends PolicyViolationDetector {

	/**
	 * Classpath location of the grandfathered-violation ledger shared by this detector and
	 * the widened {@link ProducerPatternDetector} scope. Regenerate with
	 * {@code java org.almostrealism.util.HostMathDetector <rootDir> --generate <file>};
	 * CI rejects any change that adds or alters a row.
	 */
	public static final String BASELINE_RESOURCE = "/org/almostrealism/util/host-math-violation-baseline.tsv";

	/** Rule code for host arithmetic through {@code Vector} methods. */
	public static final String VECTOR_RULE = "VECTOR_HOST_ARITHMETIC";

	/** Rule code for arithmetic on {@code getX()}/{@code getY()}/{@code getZ()} results. */
	public static final String COMPONENT_RULE = "COMPONENT_HOST_ARITHMETIC";

	/** Rule code for {@code .evaluate(} inside a {@code func(...)} lambda. */
	public static final String FUNC_RULE = "EVALUATE_IN_FUNC_LAMBDA";

	/** Guidance shared by every rule of this detector. */
	private static final String GUIDANCE =
			"Java is orchestration, not execution: express the math as Producers. VectorFeatures: " +
			"vector(x, y, z), x(v)/y(v)/z(v), dotProduct(a, b), crossProduct(a, b), length(v), normalize(v); " +
			"ArithmeticFeatures: add, subtract, multiply, divide, minus on Producers. Inside func(...) never " +
			"evaluate another Producer; compose the graph and evaluate only at the top of the call stack.";

	/** The file that defines the deprecated {@code Vector} arithmetic. */
	private static final String EXEMPT_SUFFIX = "/compute/algebra/src/main/java/org/almostrealism/algebra/Vector.java";

	/** Path fragment identifying a main Java source tree. */
	private static final String MAIN_SOURCE_FRAGMENT = "/src/main/java/";

	/** {@code Vector} arithmetic method names no Producer type declares; any receiver. */
	private static final Pattern VECTOR_ONLY = Pattern.compile(
			"\\.\\s*(addTo|subtractFrom|multiplyBy|divideBy)\\s*\\(");

	/** {@code dotProduct}/{@code crossProduct} on a receiver. */
	private static final Pattern RECEIVER_PRODUCT = Pattern.compile(
			"([\\w$]+|[)\\]])\\s*\\.\\s*(dotProduct|crossProduct)\\s*\\(");

	/** Method names shared with the Producer, Expression and {@code java.nio.file.Path} APIs. */
	private static final String SHARED = "(add|subtract|multiply|divide|minus|normalize)";

	/** A constructed or factory-made {@code Vector} used directly as a receiver. */
	private static final Pattern VECTOR_EXPRESSION_CALL = Pattern.compile(
			"(?:\\bnew\\s+Vector\\s*\\([^()]*(?:\\([^()]*\\)[^()]*)*\\)|\\bVector\\s*\\.\\s*\\w+\\s*\\([^()]*\\))"
					+ "\\s*\\.\\s*" + SHARED + "\\s*\\(");

	/** A declaration of a name with type {@code Vector}: a field, local, parameter or loop variable. */
	private static final Pattern VECTOR_DECLARATION = Pattern.compile(
			"(?<![\\w$.<])Vector\\s+([A-Za-z_$][\\w$]*)\\s*(?=[=;,):])");

	/** A component accessor call; group 1 is its receiver expression. */
	private static final Pattern COMPONENT = Pattern.compile(
			"([A-Za-z_$][\\w$]*(?:\\s*\\([^()]*\\))?)\\s*\\.\\s*get[XYZ]\\s*\\(\\s*\\)");

	/** An arithmetic operator that follows a component call, closing parentheses skipped. */
	private static final Pattern OPERATOR_AFTER = Pattern.compile(
			"^\\s*\\)*\\s*(?:[*/%]|\\+(?!\\+)|-(?![->]))");

	/** An arithmetic operator, or a negation, that precedes a component call. */
	private static final Pattern OPERATOR_BEFORE = Pattern.compile(
			"(?:[*/%]|(?<!\\+)\\+|(?<!-)-)=?\\s*\\(*\\s*$");

	/** Receivers whose {@code getX()}/{@code getY()} are input-event pixel coordinates. */
	private static final Pattern EVENT_RECEIVER = Pattern.compile("^(?:e|evt|event|\\w*Event)$");

	/** How far before and after a component call an operator is looked for, across line breaks. */
	private static final int OPERATOR_WINDOW = 200;

	/** The start of a {@code func(} call that is not a member of another object. */
	private static final Pattern FUNC_CALL = Pattern.compile("(?<![\\w$.])func\\s*\\(");

	/** An {@code evaluate(} call on a receiver. */
	private static final Pattern EVALUATE_CALL = Pattern.compile("\\.\\s*evaluate\\s*\\(");

	/** The grandfathered violations still tolerated; spent as the scan finds them. */
	private final ViolationBaseline baseline;

	/**
	 * Creates a detector that tolerates the violations grandfathered in
	 * {@link #BASELINE_RESOURCE}.
	 *
	 * @param rootDir  the root directory to scan
	 */
	public HostMathDetector(Path rootDir) {
		this(rootDir, ViolationBaseline.load(BASELINE_RESOURCE));
	}

	/**
	 * Creates a detector that tolerates the violations in the given ledger.
	 *
	 * @param rootDir   the root directory to scan
	 * @param baseline  the grandfathered violations; {@link ViolationBaseline#empty()} to
	 *                  report every violation, as when generating a fresh ledger
	 */
	public HostMathDetector(Path rootDir, ViolationBaseline baseline) {
		super(rootDir);
		this.baseline = baseline;
	}

	/**
	 * Scans a single file for host-side math.
	 *
	 * @param file  the file to scan
	 * @return this detector for chaining
	 */
	@Override
	public HostMathDetector scanFile(Path file) {
		String path = file.toString().replace('\\', '/');
		if (isExcluded(file) || !path.contains(MAIN_SOURCE_FRAGMENT) || path.endsWith(EXEMPT_SUFFIX)) {
			return this;
		}

		try {
			String content = Files.readString(file);
			String masked = maskCommentsAndStrings(content);
			String[] lines = content.split("\n", -1);
			int[] lineStarts = lineStarts(masked);
			Set<Integer> vectorLines = vectorArithmeticLines(masked, lineStarts);
			Set<Integer> componentLines = componentArithmeticLines(masked, lineStarts);
			Set<Integer> funcLines = evaluateInFuncLines(masked, lineStarts);

			for (int i = 0; i < lines.length; i++) {
				String line = lines[i].trim();
				if (vectorLines.contains(i)) report(file, i + 1, line, VECTOR_RULE,
						"Host-side Vector arithmetic. ");
				if (componentLines.contains(i)) report(file, i + 1, line, COMPONENT_RULE,
						"Arithmetic on a getX()/getY()/getZ() component in host Java. ");
				if (funcLines.contains(i)) report(file, i + 1, line, FUNC_RULE,
						".evaluate() inside a func(...) lambda computes on the host inside a Producer. ");
			}
		} catch (IOException e) {
			warn("Could not read file " + file, e);
		}

		return this;
	}

	/**
	 * Records a violation unless the ledger still grandfathers it.
	 *
	 * @param file     the file containing the violation
	 * @param lineNum  the 1-based line number
	 * @param line     the trimmed source line
	 * @param rule     the rule code
	 * @param problem  what the line does, prefixed to the shared guidance
	 */
	private void report(Path file, int lineNum, String line, String rule, String problem) {
		if (baseline.consume(rule, file, line)) return;
		violations.add(new Violation(file, lineNum, line, rule, problem + GUIDANCE));
	}

	/**
	 * Returns a pattern matching a call of a method shared with the Producer API on any
	 * identifier the masked source declares with type {@code Vector}, compiled once per file.
	 *
	 * @param masked  the comment- and string-masked source
	 * @return the receiver-call pattern, or {@code null} when the file declares no such name
	 */
	private static Pattern vectorReceiverCalls(String masked) {
		Set<String> names = new TreeSet<>();
		Matcher m = VECTOR_DECLARATION.matcher(masked);
		while (m.find()) names.add(m.group(1));
		if (names.isEmpty()) return null;

		String receivers = names.stream().map(Pattern::quote).collect(Collectors.joining("|"));
		return Pattern.compile("(?<![\\w$.])(?:" + receivers + ")\\s*\\.\\s*" + SHARED + "\\s*\\(");
	}

	/**
	 * Returns the 0-based line indices of the {@code .evaluate(} calls the masked source
	 * makes inside the arguments of a {@code func(} call. Offsets, not lines, decide
	 * containment, so a call after the closing parenthesis on the same line is not judged.
	 *
	 * @param masked      the comment- and string-masked source
	 * @param lineStarts  the offset at which each line of {@code masked} starts
	 * @return the line indices of {@code .evaluate(} calls inside {@code func(...)} arguments
	 */
	private static Set<Integer> evaluateInFuncLines(String masked, int[] lineStarts) {
		List<int[]> ranges = new ArrayList<>();
		Matcher func = FUNC_CALL.matcher(masked);
		while (func.find()) {
			int close = matchingParen(masked, func.end());
			ranges.add(new int[] {func.end(), close < 0 ? masked.length() : close});
		}

		Set<Integer> inside = new HashSet<>();
		Matcher evaluate = EVALUATE_CALL.matcher(masked);
		while (evaluate.find()) {
			int at = evaluate.start();
			if (ranges.stream().anyMatch(r -> at >= r[0] && at < r[1])) {
				inside.add(lineIndex(lineStarts, evaluate.end() - 1));
			}
		}
		return inside;
	}

	/**
	 * Returns the 0-based line indices on which the masked source calls {@code Vector} host
	 * arithmetic. The whole file is matched, so a call wrapped over several lines is judged;
	 * each is reported on the line of its method name.
	 *
	 * @param masked      the comment- and string-masked source
	 * @param lineStarts  the offset at which each line of {@code masked} starts
	 * @return the line indices of host-side vector arithmetic
	 */
	private static Set<Integer> vectorArithmeticLines(String masked, int[] lineStarts) {
		Set<Integer> found = new HashSet<>();
		Matcher only = VECTOR_ONLY.matcher(masked);
		while (only.find()) found.add(lineIndex(lineStarts, only.start(1)));

		Matcher product = RECEIVER_PRODUCT.matcher(masked);
		while (product.find()) {
			if (hasOneArgument(masked, product.end() - 1)) found.add(lineIndex(lineStarts, product.start(2)));
		}

		Pattern receivers = vectorReceiverCalls(masked);
		for (Pattern shared : receivers == null ? List.of(VECTOR_EXPRESSION_CALL)
				: List.of(receivers, VECTOR_EXPRESSION_CALL)) {
			Matcher m = shared.matcher(masked);
			while (m.find()) found.add(lineIndex(lineStarts, m.start(1)));
		}
		return found;
	}

	/**
	 * Returns the 0-based line indices on which the masked source does arithmetic on a
	 * {@code getX()}/{@code getY()}/{@code getZ()} result. The operator is looked for across
	 * line breaks, so {@code v.getX()} followed by a wrapped {@code * scale} is judged; each
	 * is reported on the line of the component call.
	 *
	 * @param masked      the comment- and string-masked source
	 * @param lineStarts  the offset at which each line of {@code masked} starts
	 * @return the line indices of component arithmetic
	 */
	private static Set<Integer> componentArithmeticLines(String masked, int[] lineStarts) {
		Set<Integer> found = new HashSet<>();
		Matcher m = COMPONENT.matcher(masked);
		while (m.find()) {
			String receiver = m.group(1).replaceAll("(?s)\\s*\\(.*", "");
			if (EVENT_RECEIVER.matcher(receiver).matches()) continue;

			String after = masked.substring(m.end(), Math.min(masked.length(), m.end() + OPERATOR_WINDOW));
			String before = masked.substring(Math.max(0, m.start() - OPERATOR_WINDOW), m.start());
			if (isOperandOfArithmetic(before, after)) found.add(lineIndex(lineStarts, m.end() - 1));
		}
		return found;
	}

	/**
	 * Whether the text around a component call makes it an operand of arithmetic.
	 *
	 * @param before  the masked text preceding the call
	 * @param after   the masked text following the call
	 * @return whether an arithmetic operator, other than string concatenation, applies to it
	 */
	private static boolean isOperandOfArithmetic(String before, String after) {
		Matcher opAfter = OPERATOR_AFTER.matcher(after);
		if (opAfter.find() && !isConcatenation(opAfter.group().replaceAll("[\\s)]", ""),
				after.substring(opAfter.end()))) {
			return true;
		}

		Matcher opBefore = OPERATOR_BEFORE.matcher(before);
		if (!opBefore.find()) return false;
		String preceding = before.substring(0, opBefore.start()).stripTrailing();
		String last = preceding.isEmpty() ? "" : preceding.substring(preceding.length() - 1);
		return !isConcatenation(opBefore.group(), last);
	}

	/**
	 * Returns the offset at which each line of {@code text} starts.
	 *
	 * @param text  the text
	 * @return the start offset of every line, in order
	 */
	private static int[] lineStarts(String text) {
		List<Integer> starts = new ArrayList<>();
		starts.add(0);
		for (int i = 0; i < text.length(); i++) {
			if (text.charAt(i) == '\n') starts.add(i + 1);
		}
		return starts.stream().mapToInt(Integer::intValue).toArray();
	}

	/**
	 * Returns the 0-based index of the line containing {@code offset}.
	 *
	 * @param lineStarts  the offset at which each line starts
	 * @param offset      a character offset
	 * @return the index of the line that contains it
	 */
	private static int lineIndex(int[] lineStarts, int offset) {
		int at = Arrays.binarySearch(lineStarts, offset);
		return at >= 0 ? at : -at - 2;
	}

	/**
	 * Whether {@code operator} is a {@code +} whose other operand is a string literal.
	 *
	 * @param operator   the operator text
	 * @param neighbour  the text on the operator's other side
	 * @return whether the operator is string concatenation
	 */
	private static boolean isConcatenation(String operator, String neighbour) {
		return operator.strip().startsWith("+") && neighbour.strip().startsWith("\"");
	}

	/**
	 * Scans the given directory and either reports unbaselined host math or writes a fresh
	 * ledger. With {@code --generate <file>}, both this detector and
	 * {@link ProducerPatternDetector} scan with no ledger, and every violation either reports
	 * is written to the file in {@link #BASELINE_RESOURCE} format.
	 *
	 * @param args  the root directory, optionally followed by {@code --generate} and an output file
	 * @throws IOException if the scan or the ledger write fails
	 */
	public static void main(String[] args) throws IOException {
		Path root = Path.of(args[0]);
		boolean generate = args.length > 2 && "--generate".equals(args[1]);
		ViolationBaseline ledger = generate ? ViolationBaseline.empty() : ViolationBaseline.load(BASELINE_RESOURCE);

		HostMathDetector detector = new HostMathDetector(root, ledger);
		detector.scan();
		ProducerPatternDetector producer = new ProducerPatternDetector(root, ledger);
		producer.scan();

		List<Violation> found = new ArrayList<>(detector.getViolations());
		found.addAll(producer.getViolations());

		if (generate) {
			found.removeIf(v -> ProducerPatternDetector.HIDDEN_OPERATION_RULE.equals(v.getRule()));
			Files.writeString(Path.of(args[2]), ViolationBaseline.of(root, found).toText());
		} else {
			found.forEach(v -> detector.log(v.toString()));
			detector.log(ledger.summary());
			if (!found.isEmpty()) System.exit(1);
		}
	}
}
