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

import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Pins the contract of {@link HostMathDetector}: each host-math shape added to a main
 * source tree is reported, the Producer forms that share a method name are not, a
 * violation grandfathered in the ledger passes while one occurrence beyond the ledger's
 * count (or an edited grandfathered line) fails, and the ledger regenerates verbatim.
 */
public class HostMathDetectorTest extends PolicyDetectorTestBase {

	/** A main-source path in a tree the original detectors never scanned. */
	private static final String MAIN = "domain/space/src/main/java/org/almostrealism/space/Shape.java";

	/**
	 * A class whose single method body is {@code lines}.
	 *
	 * @param lines  the statements of the method body
	 * @return the class source
	 */
	private static String body(String... lines) {
		StringBuilder out = new StringBuilder("public class Shape {\n\tObject f(Vector a, Vector b) {\n");
		for (String line : lines) out.append("\t\t").append(line).append('\n');
		return out.append("\t\treturn null;\n\t}\n}\n").toString();
	}

	/**
	 * Scans {@code content}, written at {@code path}, with the given ledger.
	 *
	 * @param path      the repository-relative path to write
	 * @param content   the file content
	 * @param baseline  the ledger the detector tolerates
	 * @return the violations reported
	 * @throws IOException if the file cannot be written
	 */
	private List<PolicyViolationDetector.Violation> scan(String path, String content,
														  ViolationBaseline baseline) throws IOException {
		Path file = writeSourceAt(path, content);
		HostMathDetector detector = new HostMathDetector(file.getParent(), baseline);
		detector.scanFile(file);
		return detector.getViolations();
	}

	/**
	 * The rules reported for {@code content} at {@link #MAIN} with no ledger.
	 *
	 * @param content  the file content
	 * @return the reported rule codes, in order
	 * @throws IOException if the file cannot be written
	 */
	private List<String> rules(String content) throws IOException {
		return scan(MAIN, content, ViolationBaseline.empty()).stream()
				.map(PolicyViolationDetector.Violation::getRule).collect(Collectors.toList());
	}

	/** The host-math rules, including the one {@link ProducerPatternDetector} owns. */
	private static final Set<String> HOST_MATH_RULES = Set.of(HostMathDetector.VECTOR_RULE,
			HostMathDetector.COMPONENT_RULE, ProducerPatternDetector.FUNC_RULE);

	/**
	 * The host-math rules both CI detectors report for {@code content} at {@link #MAIN} with
	 * no ledger: those of {@link HostMathDetector} and the {@code func(...)} rule of
	 * {@link ProducerPatternDetector}.
	 *
	 * @param content  the file content
	 * @return the reported host-math rule codes
	 * @throws IOException if the file cannot be written
	 */
	private Set<String> hostMathRules(String content) throws IOException {
		Path file = writeSourceAt(MAIN, content);
		HostMathDetector hostMath = new HostMathDetector(file.getParent(), ViolationBaseline.empty());
		hostMath.scanFile(file);
		ProducerPatternDetector producer = new ProducerPatternDetector(file.getParent(), ViolationBaseline.empty());
		producer.scanFile(file);
		return Stream.concat(hostMath.getViolations().stream(), producer.getViolations().stream())
				.map(PolicyViolationDetector.Violation::getRule)
				.filter(HOST_MATH_RULES::contains)
				.collect(Collectors.toSet());
	}

	/**
	 * Every case of the table shared with the edit hook's parity test is reported under
	 * the rule it names, and a {@code NONE} case is not reported.
	 */
	@Test(timeout = 10000)
	public void matchesSharedCases() throws IOException {
		int cases = 0;
		for (String row : Files.readAllLines(Path.of(getClass().getResource("host-math-cases.tsv").getPath()))) {
			if (row.startsWith("#")) continue;
			String[] parts = row.split("\t", 2);
			Set<String> expected = "NONE".equals(parts[0]) ? Set.of() : Set.of(parts[0]);
			Assert.assertEquals(parts[1], expected, hostMathRules(body(parts[1].split("\\\\n"))));
			cases++;
		}
		Assert.assertTrue(cases > 0);
	}

	/**
	 * A name declared as an array is a Vector only when indexed, so a collection of the same
	 * name elsewhere in the file is not judged.
	 */
	@Test(timeout = 10000)
	public void arrayNameIsAReceiverOnlyWhenIndexed() throws IOException {
		Assert.assertEquals(List.of(), rules(body("Vector[] points = load();", "this.points.add(q);")));
		Assert.assertEquals(List.of(HostMathDetector.VECTOR_RULE),
				rules(body("Vector points[] = load();", "Object r = points[i + 1].add(q);")));
	}

	/** Every deprecated Vector arithmetic shape is reported. */
	@Test(timeout = 10000)
	public void detectsVectorArithmetic() throws IOException {
		for (String line : new String[] {
				"color.addTo(other);", "q.subtractFrom(origin);", "v.multiplyBy(2.0);",
				"getNormal().divideBy(len);", "Vector n = edge1.crossProduct(edge2);",
				"double d = n.dotProduct(q);", "Object r = a.subtract(b);", "Object r = b.minus();",
				"a.normalize();", "Vector r = new Vector(1, 2, 3).add(b);",
				"Vector r = Vector.xAxis().multiply(2.0);"}) {
			Assert.assertEquals(line, List.of(HostMathDetector.VECTOR_RULE), rules(body(line)));
		}
	}

	/** Component arithmetic, compound assignment and negation are reported. */
	@Test(timeout = 10000)
	public void detectsComponentArithmetic() throws IOException {
		for (String line : new String[] {
				"double nn = a.getX() * a.getX() + a.getY() * a.getY();", "double d = b.getZ() - 1.0;",
				"double d = 1.0 / a.getY();", "sum += a.getX();", "double d = -a.getX();"}) {
			Assert.assertEquals(line, List.of(HostMathDetector.COMPONENT_RULE), rules(body(line)));
		}
	}

	/**
	 * Host math written inside a text block is string content, not code: the quotes within
	 * the block must not end it early, on one line or across several.
	 */
	@Test(timeout = 10000)
	public void ignoresTextBlockContents() throws IOException {
		String q = "\"";
		Assert.assertEquals(List.of(), rules(body("String s = " + q + q + q,
				q + " a.getX() * 2 " + q, "a.addTo(b);", q + q + q + ";")));
		Assert.assertEquals(List.of(HostMathDetector.VECTOR_RULE), rules(body(
				"String s = " + q + q + q, q + " x " + q + q + q + ";", "a.addTo(b);")));
	}

	/**
	 * A receiver's coordinates are pixels only when the file declares it with an input-event
	 * type. Neither its name nor an import exempts it, so geometry in an untyped lambda
	 * parameter is judged in a file that also handles events, and so is a name declared as both.
	 */
	@Test(timeout = 10000)
	public void eventReceiverIsExemptOnlyWhenDeclaredAsAnEvent() throws IOException {
		String line = "int dx = e.getX() - lastX;";
		String imported = "import java.awt.event.MouseEvent;\n";
		Assert.assertEquals(List.of(HostMathDetector.COMPONENT_RULE), rules(imported + body(line)));
		Assert.assertEquals(List.of(HostMathDetector.COMPONENT_RULE),
				rules(imported + body("Object r = points.map(hitEvent -> hitEvent.getY() * 2);")));
		Assert.assertEquals(List.of(), rules(imported + body("MouseEvent e = next();", line)));
		Assert.assertEquals(List.of(HostMathDetector.COMPONENT_RULE),
				rules(body("MouseEvent e = next();", "Vector e = at();", line)));
	}

	/**
	 * Host math wrapped over several lines is reported on the line of the call: an operator on
	 * the line after a component, a component on the line after an operator, a Vector call
	 * whose method name is on the line after its receiver, and a one-argument product whose
	 * receiver ends the previous line.
	 */
	@Test(timeout = 10000)
	public void detectsHostMathWrappedAcrossLines() throws IOException {
		String content = body("double x = a.getX()", "\t\t* 2.0;");
		List<PolicyViolationDetector.Violation> found = scan(MAIN, content, ViolationBaseline.empty());
		Assert.assertEquals(List.of(HostMathDetector.COMPONENT_RULE),
				found.stream().map(PolicyViolationDetector.Violation::getRule).collect(Collectors.toList()));
		Assert.assertEquals(3, found.get(0).getLineNumber());

		found = scan(MAIN, body("double y = 2.0 *", "\t\tb.getY();"), ViolationBaseline.empty());
		Assert.assertEquals(1, found.size());
		Assert.assertEquals(4, found.get(0).getLineNumber());

		found = scan(MAIN, body("Object r = a", "\t\t.subtract(b);"), ViolationBaseline.empty());
		Assert.assertEquals(HostMathDetector.VECTOR_RULE, found.get(0).getRule());
		Assert.assertEquals(4, found.get(0).getLineNumber());

		found = scan(MAIN, body("double d = a", "\t\t.dotProduct(", "\t\t\tb);"), ViolationBaseline.empty());
		Assert.assertEquals(1, found.size());
		Assert.assertEquals(4, found.get(0).getLineNumber());
	}

	/**
	 * Wrapping does not turn a Producer form into a violation: a two-argument product whose
	 * arguments start on the next line, a component followed by a statement on the next line,
	 * and an {@code .evaluate()} after the {@code func(...)} call has closed.
	 */
	@Test(timeout = 10000)
	public void allowsWrappedProducerForms() throws IOException {
		String content = body("Object c = Ops.o().crossProduct(", "\t\tp, q);",
				"double x = a.getX();", "-- count;",
				"Object v = func(shape(3), args -> p).get().evaluate();");
		Assert.assertEquals(List.of(), rules(content));
	}

	/** Producer forms that share a name with the Vector API, and other look-alikes, pass. */
	@Test(timeout = 10000)
	public void allowsProducerFormsAndLookAlikes() throws IOException {
		String content = body(
				"Object r = p.add(q).multiply(2.0);", "Object d = dotProduct(p, q);",
				"Object c = Ops.o().crossProduct(p, q);", "Object n = normalize(p);",
				"Object t = destination.resolve(relative).normalize();", "double x = a.getX();",
				"log(\"x=\" + a.getX());",
				"// edge1.crossProduct(edge2) is host math", "warn(\"call a.addTo(b) instead\");",
				"PackedCollection out = p.get().evaluate();");
		Assert.assertEquals(List.of(), rules(content));
	}

	/** Test sources are not judged; {@code Vector.java} is, like any other main source. */
	@Test(timeout = 10000)
	public void ignoresTestSourcesButNotVector() throws IOException {
		String content = body("a.addTo(b);");
		Assert.assertEquals(List.of(), scan("domain/space/src/test/java/ShapeTest.java", content,
				ViolationBaseline.empty()));
		Assert.assertEquals(1, scan("compute/algebra/src/main/java/org/almostrealism/algebra/Vector.java",
				content, ViolationBaseline.empty()).size());
	}

	/** A grandfathered site passes; a second occurrence and an edited line fail. */
	@Test(timeout = 10000)
	public void baselinedSitePassesAndGrowthFails() throws IOException {
		ViolationBaseline ledger = ViolationBaseline.parse(
				HostMathDetector.VECTOR_RULE + "\t" + MAIN + "\t1\ta.addTo(b);\n");
		Assert.assertEquals(List.of(), scan(MAIN, body("a.addTo(b);"), ledger));

		ledger = ViolationBaseline.parse(HostMathDetector.VECTOR_RULE + "\t" + MAIN + "\t1\ta.addTo(b);\n");
		List<PolicyViolationDetector.Violation> twice = scan(MAIN, body("a.addTo(b);", "a.addTo(b);"), ledger);
		Assert.assertEquals(1, twice.size());
		Assert.assertEquals(4, twice.get(0).getLineNumber());

		ledger = ViolationBaseline.parse(HostMathDetector.VECTOR_RULE + "\t" + MAIN + "\t1\ta.addTo(b);\n");
		Assert.assertEquals(1, scan(MAIN, body("a.addTo( b);"), ledger).size());
	}

	/** A ledger row grandfathers only the rule it names. */
	@Test(timeout = 10000)
	public void baselineRowIsScopedToItsRule() throws IOException {
		String line = "double d = a.getX() * 2;";
		ViolationBaseline ledger = ViolationBaseline.parse(
				HostMathDetector.VECTOR_RULE + "\t" + MAIN + "\t1\t" + line + "\n");
		Assert.assertEquals(1, scan(MAIN, body(line), ledger).size());
	}

	/** A damaged or missing ledger is reported, not read as one that tolerates less. */
	@Test(timeout = 10000)
	public void malformedOrMissingLedgerFails() {
		Assert.assertThrows(IllegalArgumentException.class, () -> ViolationBaseline.parse("a row with no fields\n"));
		Assert.assertThrows(IllegalStateException.class, () -> ViolationBaseline.load("/no/such/ledger.tsv"));
	}

	/** A ledger generated from a scan tolerates exactly that scan's violations. */
	@Test(timeout = 10000)
	public void generatedLedgerRoundTrips() throws IOException {
		Path root = sourceDir();
		Path file = write(root, MAIN, body("a.addTo(b);", "double d = a.getX() * 2;"));
		HostMathDetector first = new HostMathDetector(root, ViolationBaseline.empty());
		first.scanFile(file);
		Assert.assertEquals(2, first.getViolations().size());

		String text = ViolationBaseline.of(root, first.getViolations()).toText();
		Assert.assertTrue(text, text.contains(HostMathDetector.VECTOR_RULE + "\t" + MAIN + "\t1\ta.addTo(b);"));

		HostMathDetector second = new HostMathDetector(root, ViolationBaseline.parse(text));
		second.scanFile(file);
		Assert.assertFalse(second.hasViolations());
	}

	/** A generated ledger has one row per occurrence, so fixing one of several removes a row. */
	@Test(timeout = 10000)
	public void generatedLedgerHasOneRowPerOccurrence() throws IOException {
		Path root = sourceDir();
		write(root, MAIN, body("a.addTo(b);", "a.addTo(b);"));
		Path ledger = root.resolve("ledger.tsv");
		Assert.assertEquals(List.of(), HostMathDetector.generate(root, ledger));

		String row = HostMathDetector.VECTOR_RULE + "\t" + MAIN + "\t1\ta.addTo(b);";
		Assert.assertEquals(List.of(row, row), Files.readAllLines(ledger));
	}

	/** An occurrence that was fixed without removing its row is listed as unspent. */
	@Test(timeout = 10000)
	public void fixedOccurrenceLeavesAnUnspentRow() throws IOException {
		String row = HostMathDetector.VECTOR_RULE + "\t" + MAIN + "\t1\ta.addTo(b);";
		ViolationBaseline ledger = ViolationBaseline.parse(row + "\n" + row + "\n");
		scan(MAIN, body("a.addTo(b);"), ledger);
		Assert.assertEquals(List.of(row), ledger.unspent());
	}

	/**
	 * A hidden operation cannot be grandfathered, so generating a ledger returns it. The fixture's
	 * {@code get().run(} token is assembled from fragments, as in {@link ProducerPatternDetectorTest},
	 * because that rule also scans this source.
	 */
	@Test(timeout = 10000)
	public void generationReportsWhatTheLedgerCannotHold() throws IOException {
		Path root = sourceDir();
		write(root, MAIN, body("ops.add(() -> () -> op.get()." + "run());", "a.addTo(b);"));
		Path ledger = root.resolve("ledger.tsv");

		List<PolicyViolationDetector.Violation> rejected = HostMathDetector.generate(root, ledger);
		Assert.assertEquals(List.of(ProducerPatternDetector.HIDDEN_OPERATION_RULE), rejected.stream()
				.map(PolicyViolationDetector.Violation::getRule).collect(Collectors.toList()));
		Assert.assertEquals(1, Files.readAllLines(ledger).size());
	}

	/**
	 * Every row of both committed ledgers still matches a violation in the repository. A site
	 * that was fixed takes its row with it; a row left behind would tolerate a new violation.
	 */
	@Test(timeout = 120000)
	public void committedLedgersMatchTheSource() throws IOException {
		Path root = Path.of("").toAbsolutePath();
		while (!Files.exists(root.resolve("engine/utils/pom.xml"))) root = root.getParent();

		ViolationBaseline ledger = ViolationBaseline.load(HostMathDetector.BASELINE_RESOURCE);
		HostMathDetector.scanAll(root, ledger);
		Assert.assertEquals(List.of(), ledger.unspent());

		SetMemLiteralsDetector setMem = new SetMemLiteralsDetector(root);
		setMem.scan();
		Assert.assertEquals(List.of(), setMem.unspentExemptions());
	}

	/** The composite detector reports a new violation in any main tree. */
	@Test(timeout = 10000)
	public void compositeDetectorReportsHostMath() throws IOException {
		Path file = writeSourceAt("engine/render/src/main/java/org/almostrealism/render/Lens.java",
				body("a.addTo(b);"));
		CodePolicyViolationDetector detector = new CodePolicyViolationDetector(file.getParent());
		detector.scanFile(file);
		Assert.assertTrue(detector.getViolations().stream()
				.anyMatch(v -> HostMathDetector.VECTOR_RULE.equals(v.getRule())));
	}
}
