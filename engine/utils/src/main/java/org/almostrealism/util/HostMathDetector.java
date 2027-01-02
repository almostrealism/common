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
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Detects host-side Java math in main source trees.
 *
 * <p>Java is the orchestration language of this project, not the execution language:
 * numeric work is described as {@code CollectionProducer} graphs that compile to a
 * kernel, never computed in host Java. This detector reports two shapes of host math
 * in every {@code src/main/java} tree:</p>
 * <ul>
 *   <li>{@link #VECTOR_RULE} — a call to the deprecated host arithmetic of {@code Vector}:
 *       {@code addTo}, {@code subtractFrom}, {@code multiplyBy} or {@code divideBy} on any
 *       receiver (no Producer declares these names); {@code dotProduct}/{@code crossProduct}
 *       with one argument on a receiver (the Producer forms take both operands);
 *       {@code add}, {@code subtract}, {@code multiply}, {@code divide}, {@code minus} or
 *       {@code normalize} on a receiver known to be a {@code Vector} — a name the file
 *       declares with that type or its subclass {@code Vertex}, or an element of an array it
 *       declares, a {@code new Vector(...)}, or a static {@code Vector} factory; and any static
 *       {@code double[]} arithmetic of {@code VectorMath}.</li>
 *   <li>{@link #COMPONENT_RULE} — arithmetic ({@code + - * / %}, a compound assignment, a
 *       negation or a {@code Math} method, through any primitive cast) on a
 *       {@code getX()}/{@code getY()}/{@code getZ()} result, or on {@code length()} or an alias
 *       accessor such as {@code x()} or {@code getA()} of a name the file declares as a
 *       {@code Vector} or {@code Pair}. A {@code +} beside a string literal is concatenation and
 *       is not judged. Neither is a receiver the file declares with a pointer input-event
 *       type of AWT or JavaFX ({@code MouseEvent e}, {@code ScrollEvent e}), whose coordinates
 *       are pixels; any other type named {@code ...Event} is judged, and only the declared type
 *       exempts it, so an untyped lambda parameter is judged whatever its name.</li>
 * </ul>
 *
 * <p>Host computation inside a {@code func(...)} lambda is the
 * {@link ProducerPatternDetector#FUNC_RULE} of {@link ProducerPatternDetector}, which owns
 * every {@code .evaluate()}/{@code .toDouble()} rule, so a line is judged under one rule code.</p>
 *
 * <p>A file without a finding is not certified free of host math: detection is textual.
 * It does not follow a component into a local variable or an argument of any other method
 * ({@code double x = v.getX(); x * x}), does not know the type a method returns
 * ({@code getNormal().subtract(v)}), and does not judge test sources.</p>
 *
 * <p>The PreToolUse hook {@code .claude/hooks/block-host-math.sh} judges the lines an agent's
 * edit adds, for these two rules and {@link ProducerPatternDetector#FUNC_RULE}, so that a
 * violation is refused before it is written. It runs before every edit, without a compiled
 * classpath, so it is a separate program; the policy itself is {@link #PATTERNS_RESOURCE},
 * which both read, and both are tested against one table of cases,
 * {@code host-math-cases.tsv}. This detector covers every other route a change can take.</p>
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

	/**
	 * Classpath location of the regular expressions of the policy, one {@code NAME<TAB>REGEX}
	 * row each. The edit hook reads the same file, so neither program holds a copy.
	 */
	public static final String PATTERNS_RESOURCE = "/org/almostrealism/util/host-math-patterns.tsv";

	/** Rule code for host arithmetic through {@code Vector} or {@code VectorMath} methods. */
	public static final String VECTOR_RULE = "VECTOR_HOST_ARITHMETIC";

	/** Rule code for arithmetic on the components of a {@code Vector} or {@code Pair}. */
	public static final String COMPONENT_RULE = "COMPONENT_HOST_ARITHMETIC";

	/** Guidance shared by every rule of this detector. */
	private static final String GUIDANCE =
			"Java is orchestration, not execution: express the math as Producers. VectorFeatures: " +
			"vector(x, y, z), x(v)/y(v)/z(v), dotProduct(a, b), crossProduct(a, b), length(v), normalize(v); " +
			"ArithmeticFeatures: add, subtract, multiply, divide, minus on Producers.";

	/** Path fragment identifying a main Java source tree. */
	private static final String MAIN_SOURCE_FRAGMENT = "/src/main/java/";

	/** The expressions of {@link #PATTERNS_RESOURCE} by name, references to earlier rows expanded. */
	private static final Map<String, String> EXPRESSIONS = loadExpressions();

	/** How far before and after a component call an operator is looked for, across line breaks. */
	private static final int OPERATOR_WINDOW = Integer.parseInt(expression("OPERATOR_WINDOW"));

	/** The calls that are host arithmetic whatever their arguments; group 1 is the method. */
	private static final List<Pattern> VECTOR_CALLS = List.of(
			pattern("VECTOR_ONLY"), pattern("VECTOR_MATH"), pattern("VECTOR_EXPRESSION_CALL"));

	/** {@code dotProduct}/{@code crossProduct} on a receiver; group 2 is the method. */
	private static final Pattern RECEIVER_PRODUCT = pattern("RECEIVER_PRODUCT");

	/** A declaration of a {@code Vector}, {@code Pair} or array of them: 1 type, 2 and 4 array marker, 3 name. */
	private static final Pattern VALUE_DECLARATION = pattern("VALUE_DECLARATION");

	/** A component accessor call: group 1 is any qualifier, 2 the receiver, 3 the accessor. */
	private static final Pattern COMPONENT = pattern("COMPONENT");

	/** The accessors judged on any receiver; the others only on a declared {@code Vector} or {@code Pair}. */
	private static final Pattern COMPONENT_ANY_RECEIVER = pattern("COMPONENT_ANY_RECEIVER");

	/** An arithmetic operator that follows a component call. */
	private static final Pattern OPERATOR_AFTER = pattern("OPERATOR_AFTER");

	/** An arithmetic operator, or a negation, that precedes a component call. */
	private static final Pattern OPERATOR_BEFORE = pattern("OPERATOR_BEFORE");

	/** A {@code Math} call of which a component call is a direct argument. */
	private static final Pattern MATH_BEFORE = pattern("MATH_BEFORE");

	/** A name declared with a pointer input-event type of AWT or JavaFX; group 1 is the name. */
	private static final Pattern EVENT_DECLARATION = pattern("EVENT_DECLARATION");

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
	 * Reads {@link #PATTERNS_RESOURCE}, replacing each reference to an earlier row by its expression.
	 *
	 * @return the expressions by name
	 */
	private static Map<String, String> loadExpressions() {
		Map<String, String> expressions = new LinkedHashMap<>();

		try (InputStream in = HostMathDetector.class.getResourceAsStream(PATTERNS_RESOURCE)) {
			if (in == null) throw new IllegalStateException("Missing " + PATTERNS_RESOURCE);

			for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
				if (line.startsWith("#")) continue;
				String[] row = line.split("\t", 2);
				String expression = row[1];
				for (Map.Entry<String, String> earlier : expressions.entrySet()) {
					expression = expression.replace("{{" + earlier.getKey() + "}}", earlier.getValue());
				}
				expressions.put(row[0], expression);
			}
		} catch (IOException e) {
			throw new RuntimeException("Could not read " + PATTERNS_RESOURCE, e);
		}

		return expressions;
	}

	/**
	 * Returns the expression {@link #PATTERNS_RESOURCE} holds under a name.
	 *
	 * @param name  the row name
	 * @return the expression
	 * @throws IllegalArgumentException if there is no such row
	 */
	private static String expression(String name) {
		String expression = EXPRESSIONS.get(name);
		if (expression == null) throw new IllegalArgumentException("No host-math pattern " + name);
		return expression;
	}

	/**
	 * Returns the compiled pattern {@link #PATTERNS_RESOURCE} holds under a name.
	 *
	 * @param name  the row name
	 * @return the pattern
	 */
	static Pattern pattern(String name) {
		return Pattern.compile(expression(name));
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
	 * Returns the names the masked source declares with a type that a declaration pattern matches.
	 *
	 * @param masked       the comment- and string-masked source
	 * @param declaration  the declaration pattern
	 * @param group        the group of the pattern that holds the name
	 * @return the declared names
	 */
	private static Set<String> declaredNames(String masked, Pattern declaration, int group) {
		Set<String> names = new HashSet<>();
		Matcher m = declaration.matcher(masked);
		while (m.find()) names.add(m.group(group));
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
			if (m.group(1).startsWith("Pair")) continue;
			boolean array = !m.group(2).isEmpty() || !m.group(4).isEmpty();
			receivers.add(Pattern.quote(m.group(3)) + (array ? expression("ELEMENT") : ""));
		}

		return receivers.isEmpty() ? null : Pattern.compile(expression("VECTOR_RECEIVER_CALL")
				.replace("{{RECEIVERS}}", String.join("|", receivers)));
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
		for (Pattern call : VECTOR_CALLS) calls.add(call.matcher(masked));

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
		Set<String> declared = declaredNames(masked, VALUE_DECLARATION, 3);
		Set<String> events = declaredNames(masked, EVENT_DECLARATION, 1);
		Matcher m = COMPONENT.matcher(masked);
		while (m.find()) {
			if (!isComponent(m.group(1), m.group(2), m.group(3), declared, events)) continue;

			String after = masked.substring(m.end(), Math.min(masked.length(), m.end() + OPERATOR_WINDOW));
			String before = masked.substring(Math.max(0, m.start() - OPERATOR_WINDOW), m.start());
			if (isOperandOfArithmetic(before, after)) found.add(countLines(masked, m.start(3)));
		}
		return found;
	}

	/**
	 * Whether an accessor call reads a component this rule judges: {@code getX()},
	 * {@code getY()} or {@code getZ()} on anything but a name the file declares only with an
	 * input-event type, or any other accessor on a name it declares as a {@code Vector} or
	 * {@code Pair}.
	 *
	 * @param qualifier  what precedes the receiver, such as {@code this.}; may be {@code null}
	 * @param receiver   the receiver; {@code null} when there is none or it is not a plain name
	 * @param accessor   the accessor name
	 * @param declared   the names the file declares as a {@code Vector} or {@code Pair}
	 * @param events     the names the file declares with an input-event type
	 * @return whether the call is judged
	 */
	private static boolean isComponent(String qualifier, String receiver, String accessor,
									   Set<String> declared, Set<String> events) {
		String name = receiver == null ? "" : receiver.replaceAll("(?s)\\s*[(\\[].*", "");
		String owner = qualifier == null ? "" : qualifier.replaceAll("\\s", "");
		boolean own = owner.isEmpty() || "this.".equals(owner);
		if (own && declared.contains(name)) return true;
		return COMPONENT_ANY_RECEIVER.matcher(accessor).find() && !(own && events.contains(name));
	}

	/**
	 * Whether the text around a component call makes it an operand of arithmetic, or a direct
	 * argument of a {@code Math} method.
	 *
	 * @param before  the masked text preceding the call
	 * @param after   the masked text following the call
	 * @return whether a {@code Math} method, or an arithmetic operator other than string
	 *         concatenation, applies to it
	 */
	private static boolean isOperandOfArithmetic(String before, String after) {
		if (MATH_BEFORE.matcher(before).find()) return true;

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
	 * Scans a directory with both detectors that share {@link #BASELINE_RESOURCE}: this one and
	 * {@link ProducerPatternDetector}.
	 *
	 * @param root    the root directory to scan
	 * @param ledger  the grandfathered violations; spent as the scan finds them, so that
	 *                {@link ViolationBaseline#unspent()} then lists what no longer matches code
	 * @return the violations the ledger does not tolerate
	 * @throws IOException if the scan fails
	 */
	public static List<Violation> scanAll(Path root, ViolationBaseline ledger) throws IOException {
		HostMathDetector hostMath = new HostMathDetector(root, ledger);
		hostMath.scan();
		ProducerPatternDetector producer = new ProducerPatternDetector(root, ledger);
		producer.scan();

		List<Violation> found = new ArrayList<>(hostMath.getViolations());
		found.addAll(producer.getViolations());
		return found;
	}

	/**
	 * Writes a fresh ledger of the violations in a directory. A
	 * {@link ProducerPatternDetector#HIDDEN_OPERATION_RULE} violation is never grandfathered, so
	 * it is returned rather than written: it has to be fixed.
	 *
	 * @param root    the root directory to scan
	 * @param output  the file to write, in {@link #BASELINE_RESOURCE} format
	 * @return the violations the ledger cannot hold
	 * @throws IOException if the scan or the write fails
	 */
	public static List<Violation> generate(Path root, Path output) throws IOException {
		List<Violation> ledgered = new ArrayList<>();
		List<Violation> rejected = new ArrayList<>();
		for (Violation v : scanAll(root, ViolationBaseline.empty())) {
			(ProducerPatternDetector.HIDDEN_OPERATION_RULE.equals(v.getRule()) ? rejected : ledgered).add(v);
		}

		Files.writeString(output, ViolationBaseline.of(root, ledgered).toText());
		return rejected;
	}

	/**
	 * Scans the given directory and reports unbaselined host math and ledger rows that match no
	 * code or, with {@code --generate <file>}, writes a fresh ledger and reports the violations
	 * it cannot hold. Exits with status 1 when there is anything to fix.
	 *
	 * @param args  the root directory, optionally followed by {@code --generate} and an output file
	 * @throws IOException if the scan or the ledger write fails
	 */
	public static void main(String[] args) throws IOException {
		Path root = Path.of(args[0]);
		boolean generate = args.length > 2 && "--generate".equals(args[1]);
		ViolationBaseline ledger = generate ? ViolationBaseline.empty() : ViolationBaseline.load(BASELINE_RESOURCE);

		List<Violation> found = generate ? generate(root, Path.of(args[2])) : scanAll(root, ledger);
		List<String> stale = ledger.unspent();

		HostMathDetector detector = new HostMathDetector(root, ledger);
		found.forEach(v -> detector.log(v.toString()));
		stale.forEach(row -> detector.log("Ledger row matches no code, remove it: " + row));
		if (!generate) detector.log(ledger.summary());
		if (!found.isEmpty() || !stale.isEmpty()) System.exit(1);
	}
}
