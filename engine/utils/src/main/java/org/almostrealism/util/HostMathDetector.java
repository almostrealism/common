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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
 *       with one argument on a receiver (the Producer forms take both operands);
 *       {@code add}, {@code subtract}, {@code multiply}, {@code divide}, {@code minus} or
 *       {@code normalize} on a receiver known to be a {@code Vector} — a name the file
 *       declares with that type or an element of an array it declares, a
 *       {@code new Vector(...)}, or a static {@code Vector} factory; and any static
 *       {@code double[]} arithmetic of {@code VectorMath}.</li>
 *   <li>{@link #COMPONENT_RULE} — arithmetic ({@code + - * / %}, a compound assignment or a
 *       negation) on a {@code getX()}/{@code getY()}/{@code getZ()} result, or on
 *       {@code length()} or an alias accessor such as {@code x()} or {@code getA()} of a name
 *       the file declares as a {@code Vector} or {@code Pair}. A {@code +} beside a string
 *       literal is concatenation, and a receiver named like an input event ({@code e},
 *       {@code evt}, {@code event}, {@code ...Event}) holds pixel coordinates unless the
 *       file declares it as a {@code Vector} or {@code Pair}, so neither is judged.</li>
 *   <li>{@link #FUNC_RULE} — {@code .evaluate(}, {@code .toDouble(}, {@code .doubleStream(} or
 *       {@code .toArray(} inside the arguments of a {@code func(} call, which hides host
 *       computation inside something that looks like a Producer. A {@code func} lambda is
 *       never a pipeline boundary, so nothing is exempt.</li>
 * </ul>
 *
 * <p>A file without a finding is not certified free of host math: detection is textual.
 * It does not follow a component into a local variable or a method argument
 * ({@code double x = v.getX(); x * x}, {@code Math.sqrt(v.getX())}), does not know the type
 * a method returns ({@code getNormal().subtract(v)}), and does not judge test sources.</p>
 *
 * <p>The PreToolUse hook {@code .claude/hooks/block-host-math.sh} judges the lines an agent's
 * edit adds, so that a violation is refused before it is written. It matches one added line at
 * a time and knows fewer shapes than this detector, which is the backstop for those and for
 * every other route a change can take. Both are tested against one table of cases,
 * {@code host-math-cases.tsv}, which records each shape the hook does not refuse.</p>
 *
 * <p>Violations already on the main branch when this detector is merged are grandfathered in
 * {@link #BASELINE_RESOURCE}; from that merge on the ledger may only shrink, and anything
 * else fails the build.</p>
 *
 * @see ViolationBaseline
 * @see ProducerPatternDetector
 */
public class HostMathDetector extends PolicyViolationDetector {

	/**
	 * Classpath location of the grandfathered-violation ledger shared by this detector and
	 * the widened {@link ProducerPatternDetector} scope. Regenerate with
	 * {@code java org.almostrealism.util.HostMathDetector <rootDir> --generate <file>};
	 * once the ledger is on the main branch, CI rejects any change that adds or alters a row.
	 */
	public static final String BASELINE_RESOURCE = "/org/almostrealism/util/host-math-violation-baseline.tsv";

	/** Rule code for host arithmetic through {@code Vector} or {@code VectorMath} methods. */
	public static final String VECTOR_RULE = "VECTOR_HOST_ARITHMETIC";

	/** Rule code for arithmetic on the components of a {@code Vector} or {@code Pair}. */
	public static final String COMPONENT_RULE = "COMPONENT_HOST_ARITHMETIC";

	/** Rule code for host computation inside a {@code func(...)} lambda. */
	public static final String FUNC_RULE = "HOST_COMPUTATION_IN_FUNC_LAMBDA";

	/** Guidance shared by every rule of this detector. */
	private static final String GUIDANCE =
			"Java is orchestration, not execution: express the math as Producers. VectorFeatures: " +
			"vector(x, y, z), x(v)/y(v)/z(v), dotProduct(a, b), crossProduct(a, b), length(v), normalize(v); " +
			"ArithmeticFeatures: add, subtract, multiply, divide, minus on Producers. Inside func(...) never " +
			"evaluate another Producer; compose the graph and evaluate only at the top of the call stack.";

	/** Path fragment identifying a main Java source tree. */
	private static final String MAIN_SOURCE_FRAGMENT = "/src/main/java/";

	/** How far before and after a component call an operator is looked for, across line breaks. */
	private static final int OPERATOR_WINDOW = 200;

	/** {@code Vector} arithmetic method names no Producer type declares; any receiver. */
	private static final Pattern VECTOR_ONLY = Pattern.compile(
			"\\.\\s*(addTo|subtractFrom|multiplyBy|divideBy)\\s*\\(");

	/** The static {@code double[]} arithmetic of {@code VectorMath}; {@code clone} only copies. */
	private static final Pattern VECTOR_MATH = Pattern.compile(
			"\\bVectorMath\\s*\\.\\s*(?!clone\\b)(\\w+)\\s*\\(");

	/** {@code dotProduct}/{@code crossProduct} on a receiver. */
	private static final Pattern RECEIVER_PRODUCT = Pattern.compile(
			"([\\w$]+|[)\\]])\\s*\\.\\s*(dotProduct|crossProduct)\\s*\\(");

	/** A call of a method whose name the Producer, Expression and {@code java.nio.file.Path} APIs share. */
	private static final String SHARED_CALL =
			"\\s*\\.\\s*(add|subtract|multiply|divide|minus|normalize)\\s*\\(";

	/** A constructed or factory-made {@code Vector} used directly as a receiver. */
	private static final Pattern VECTOR_EXPRESSION_CALL = Pattern.compile(
			"(?:\\bnew\\s+Vector\\s*\\([^()]*(?:\\([^()]*\\)[^()]*)*\\)|\\bVector\\s*\\.\\s*\\w+\\s*\\([^()]*\\))"
					+ SHARED_CALL);

	/** One or more array indices. */
	private static final String ELEMENT = "(?:\\s*\\[[^\\[\\]]*\\])+";

	/**
	 * A field, local, parameter or loop variable declared as a {@code Vector} or {@code Pair},
	 * or an array of them: group 1 is the type, 2 and 4 any array marker, 3 the name.
	 */
	private static final Pattern VALUE_DECLARATION = Pattern.compile(
			"(?<![\\w$.<])(Vector|Pair(?:\\s*<[^<>;]*>)?)((?:\\s*\\[\\s*\\]|\\s*\\.\\.\\.)*)"
					+ "\\s+([A-Za-z_$][\\w$]*)((?:\\s*\\[\\s*\\])*)\\s*(?=[=;,):])");

	/** A name, a call or an array element, as one segment of a receiver expression. */
	private static final String SEGMENT = "[A-Za-z_$][\\w$]*(?:\\s*\\([^()]*\\)|" + ELEMENT + ")?";

	/** A component accessor call: group 1 is any qualifier, 2 the receiver, 3 the accessor. */
	private static final Pattern COMPONENT = Pattern.compile(
			"(?:((?:" + SEGMENT + "\\s*\\.\\s*)*)(" + SEGMENT + ")\\s*\\.\\s*|[)\\]]\\s*\\.\\s*|(?<![\\w$.]))"
					+ "(get[XYZ]|getA|getB|getLeft|getRight|getTheta|getPhi|length"
					+ "|x|y|a|b|left|right|theta|phi|r|i|_1|_2)\\s*\\(\\s*\\)");

	/** The accessors judged on any receiver; the others only on a declared {@code Vector} or {@code Pair}. */
	private static final Pattern COMPONENT_ANY_RECEIVER = Pattern.compile("^get[XYZ]$");

	/** An arithmetic operator that follows a component call, closing parentheses skipped. */
	private static final Pattern OPERATOR_AFTER = Pattern.compile(
			"^\\s*\\)*\\s*(?:[*/%]|\\+(?!\\+)|-(?![->]))");

	/** An arithmetic operator, or a negation, that precedes a component call. */
	private static final Pattern OPERATOR_BEFORE = Pattern.compile(
			"(?:[*/%]|(?<!\\+)\\+|(?<!-)-)=?\\s*\\(*\\s*$");

	/** Receivers whose {@code getX()}/{@code getY()} are pixels, unless declared as a {@code Vector} or {@code Pair}. */
	private static final Pattern EVENT_RECEIVER = Pattern.compile("^(?:e|evt|event|\\w*Event)$");

	/** The start of a {@code func(} call that is not a member of another object. */
	private static final Pattern FUNC_CALL = Pattern.compile("(?<![\\w$.])func\\s*\\(");

	/** A call that computes or reads collection contents on the host. */
	private static final Pattern HOST_CALL = Pattern.compile(
			"\\.\\s*(evaluate|toDouble|doubleStream|toArray)\\s*\\(");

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
		if (isExcluded(file) || !file.toString().replace('\\', '/').contains(MAIN_SOURCE_FRAGMENT)) {
			return this;
		}

		try {
			String content = Files.readString(file);
			String masked = maskCommentsAndStrings(content);

			for (int line : vectorArithmeticLines(masked)) report(file, content, line, VECTOR_RULE,
					"Host-side Vector arithmetic. ");
			for (int line : componentArithmeticLines(masked)) report(file, content, line, COMPONENT_RULE,
					"Arithmetic on a Vector or Pair component in host Java. ");
			for (int line : hostCallInFuncLines(masked)) report(file, content, line, FUNC_RULE,
					"A host read or .evaluate() inside a func(...) lambda computes on the host inside a Producer. ");
		} catch (IOException e) {
			warn("Could not read file " + file, e);
		}

		return this;
	}

	/**
	 * Records a violation unless the ledger still grandfathers it.
	 *
	 * @param file     the file containing the violation
	 * @param content  the content of the file
	 * @param lineNum  the 1-based line number
	 * @param rule     the rule code
	 * @param problem  what the line does, prefixed to the shared guidance
	 */
	private void report(Path file, String content, int lineNum, String rule, String problem) {
		String line = lineText(content, lineNum);
		if (baseline.consume(rule, file, line)) return;
		violations.add(new Violation(file, lineNum, line, rule, problem + GUIDANCE));
	}

	/**
	 * Returns the names the masked source declares as a {@code Vector} or {@code Pair}, or as
	 * an array of them.
	 *
	 * @param masked  the comment- and string-masked source
	 * @return the declared names
	 */
	private static Set<String> declaredNames(String masked) {
		Set<String> names = new HashSet<>();
		Matcher m = VALUE_DECLARATION.matcher(masked);
		while (m.find()) names.add(m.group(3));
		return names;
	}

	/**
	 * Returns a pattern matching a call of a method shared with the Producer API on a name the
	 * masked source declares as a {@code Vector}, or on an element of a declared array.
	 *
	 * @param masked  the comment- and string-masked source
	 * @return the receiver-call pattern, or {@code null} when the file declares no such name
	 */
	private static Pattern vectorReceiverCalls(String masked) {
		Set<String> receivers = new TreeSet<>();
		Matcher m = VALUE_DECLARATION.matcher(masked);
		while (m.find()) {
			if (!"Vector".equals(m.group(1))) continue;
			boolean array = !m.group(2).isEmpty() || !m.group(4).isEmpty();
			receivers.add(Pattern.quote(m.group(3)) + (array ? ELEMENT : ""));
		}

		return receivers.isEmpty() ? null : Pattern.compile("(?<![\\w$.])(?:this\\s*\\.\\s*)?(?:" +
				String.join("|", receivers) + ")" + SHARED_CALL);
	}

	/**
	 * Returns the line numbers of the calls inside the arguments of a {@code func(} call that
	 * compute or read collection contents on the host. Offsets, not lines, decide containment,
	 * so a call after the closing parenthesis on the same line is not judged.
	 *
	 * @param masked  the comment- and string-masked source
	 * @return the 1-based line numbers, in order
	 */
	private Set<Integer> hostCallInFuncLines(String masked) {
		Set<Integer> found = new TreeSet<>();
		Matcher func = FUNC_CALL.matcher(masked);
		while (func.find()) {
			int close = matchingParen(masked, func.end());
			Matcher call = HOST_CALL.matcher(masked).region(func.end(), close < 0 ? masked.length() : close);
			while (call.find()) found.add(countLines(masked, call.start(1)));
		}
		return found;
	}

	/**
	 * Returns the line numbers on which the masked source calls {@code Vector} or
	 * {@code VectorMath} host arithmetic. The whole file is matched, so a call wrapped over
	 * several lines is judged; each is reported on the line of its method name.
	 *
	 * @param masked  the comment- and string-masked source
	 * @return the 1-based line numbers, in order
	 */
	private Set<Integer> vectorArithmeticLines(String masked) {
		Set<Integer> found = new TreeSet<>();
		Matcher product = RECEIVER_PRODUCT.matcher(masked);
		while (product.find()) {
			if (hasOneArgument(masked, product.end() - 1)) found.add(countLines(masked, product.start(2)));
		}

		List<Matcher> calls = new ArrayList<>();
		for (Pattern call : List.of(VECTOR_ONLY, VECTOR_MATH, VECTOR_EXPRESSION_CALL)) {
			calls.add(call.matcher(masked));
		}

		Pattern receivers = vectorReceiverCalls(masked);
		if (receivers != null) calls.add(receivers.matcher(masked));

		for (Matcher call : calls) {
			while (call.find()) found.add(countLines(masked, call.start(1)));
		}
		return found;
	}

	/**
	 * Returns the line numbers on which the masked source does arithmetic on a component of a
	 * {@code Vector} or {@code Pair}. The operator is looked for across line breaks, so
	 * {@code v.getX()} followed by a wrapped {@code * scale} is judged; each is reported on
	 * the line of the accessor.
	 *
	 * @param masked  the comment- and string-masked source
	 * @return the 1-based line numbers, in order
	 */
	private Set<Integer> componentArithmeticLines(String masked) {
		Set<Integer> found = new TreeSet<>();
		Set<String> declared = declaredNames(masked);
		Matcher m = COMPONENT.matcher(masked);
		while (m.find()) {
			if (!isComponent(m.group(1), m.group(2), m.group(3), declared)) continue;

			String after = masked.substring(m.end(), Math.min(masked.length(), m.end() + OPERATOR_WINDOW));
			String before = masked.substring(Math.max(0, m.start() - OPERATOR_WINDOW), m.start());
			if (isOperandOfArithmetic(before, after)) found.add(countLines(masked, m.start(3)));
		}
		return found;
	}

	/**
	 * Whether an accessor call reads a component this rule judges: {@code getX()},
	 * {@code getY()} or {@code getZ()} on anything but an input event, or any other accessor on
	 * a name of the file declared as a {@code Vector} or {@code Pair}.
	 *
	 * @param qualifier  what precedes the receiver, such as {@code this.}; may be {@code null}
	 * @param receiver   the receiver; {@code null} when there is none or it is not a plain name
	 * @param accessor   the accessor name
	 * @param declared   the names the file declares as a {@code Vector} or {@code Pair}
	 * @return whether the call is judged
	 */
	private static boolean isComponent(String qualifier, String receiver, String accessor, Set<String> declared) {
		String name = receiver == null ? "" : receiver.replaceAll("(?s)\\s*[(\\[].*", "");
		String owner = qualifier == null ? "" : qualifier.replaceAll("\\s", "");
		if (declared.contains(name) && (owner.isEmpty() || "this.".equals(owner))) return true;
		return COMPONENT_ANY_RECEIVER.matcher(accessor).find() && !EVENT_RECEIVER.matcher(name).find();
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
