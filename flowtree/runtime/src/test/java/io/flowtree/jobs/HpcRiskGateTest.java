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

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static io.flowtree.jobs.HpcRiskGate.Signal;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests of {@link HpcRiskGate}: every signal fires on the shape it names and stays silent on the
 * nearest ordinary code, so the HPC design review spends a session only where a rule may be broken.
 */
public class HpcRiskGateTest extends TestSuiteBase {

	/** The gate under test. */
	private final HpcRiskGate gate = new HpcRiskGate();

	/**
	 * Evaluates added lines of an existing production class with no readable source.
	 *
	 * @param lines the added lines
	 * @return the signals that fired
	 */
	private EnumSet<Signal> production(String... lines) {
		return gate.evaluate(false, false, List.of(lines), null);
	}

	/**
	 * Evaluates added lines of an existing test class.
	 *
	 * @param lines the added lines
	 * @return the signals that fired
	 */
	private EnumSet<Signal> test(String... lines) {
		return gate.evaluate(true, false, List.of(lines), null);
	}

	/** Taking a memory provider from the hardware and moving data onto it fires; reading precision does not. */
	@Test(timeout = 30000)
	public void deviceChoice() {
		assertTrue(production("MemoryProvider p = Hardware.getLocalHardware().getDataContext().getKernelMemoryProvider();")
				.contains(Signal.DEVICE_CHOICE));
		assertTrue(production("weight.getRootDelegate().reallocate(kernel);").contains(Signal.DEVICE_CHOICE));
		assertTrue(production("dictionary.moveToKernelMemory();").contains(Signal.DEVICE_CHOICE));
		assertTrue(production("ComputeContext<?> c = Hardware.getLocalHardware().getComputeContext();")
				.contains(Signal.DEVICE_CHOICE));
		assertFalse(production("double eps = Hardware.getLocalHardware().getPrecision().epsilon();")
				.contains(Signal.DEVICE_CHOICE));
	}

	/** Evaluating a producer fires; declaring an evaluate method does not. */
	@Test(timeout = 30000)
	public void evaluation() {
		assertTrue(production("PackedCollection out = model.forward(x).evaluate();").contains(Signal.EVALUATION));
		assertTrue(production("op.get().evaluate(args);").contains(Signal.EVALUATION));
		assertTrue(production("Runnable r = () -> setup.get().run();").contains(Signal.EVALUATION));
		assertFalse(production("public PackedCollection evaluate(Object... args) {").contains(Signal.EVALUATION));
	}

	/** A host access inside a loop the branch added fires; a single read outside a loop does not. */
	@Test(timeout = 30000)
	public void hostElementLoop() {
		assertTrue(production(
				"for (int i = 0; i < n; i++) {",
				"    out.setMem(i, values[i]);",
				"}").contains(Signal.HOST_ELEMENT_LOOP));
		assertTrue(production("IntStream.range(0, n).forEach(i -> total[i] = data.toDouble(i));")
				.contains(Signal.HOST_ELEMENT_LOOP));
		assertFalse(production("double first = data.toDouble(0);").contains(Signal.HOST_ELEMENT_LOOP));
	}

	/** Arithmetic on a value read from a collection fires; arithmetic only inside the index does not. */
	@Test(timeout = 30000)
	public void javaTensorArithmetic() {
		assertTrue(production("sum += weights.toDouble(i) * x.toDouble(j);").contains(Signal.JAVA_TENSOR_ARITHMETIC));
		assertTrue(production("double s = 1.0 / (1.0 + Math.exp(-h.toDouble(i)));")
				.contains(Signal.JAVA_TENSOR_ARITHMETIC));
		assertFalse(production("double v = x.toDouble(i * stride + 1);").contains(Signal.JAVA_TENSOR_ARITHMETIC));
	}

	/**
	 * An unspaced binary {@code +} or {@code -} on a value read from a collection fires; an increment,
	 * a decrement or a lambda arrow on the same line as a read does not.
	 */
	@Test(timeout = 30000)
	public void unspacedTensorArithmetic() {
		assertTrue(production("sum = sum+x.toDouble(i);").contains(Signal.JAVA_TENSOR_ARITHMETIC));
		assertTrue(production("double d = a.toDouble(i)-b.toDouble(i);").contains(Signal.JAVA_TENSOR_ARITHMETIC));
		assertTrue(production("double d = offsets[k]-x.toDouble(k);").contains(Signal.JAVA_TENSOR_ARITHMETIC));
		assertTrue(production("double d = (x.toDouble(k))+1;").contains(Signal.JAVA_TENSOR_ARITHMETIC));
		assertFalse(production("values[i++] = x.toDouble(j);").contains(Signal.JAVA_TENSOR_ARITHMETIC));
		assertFalse(production("values[i--] = x.toDouble(j);").contains(Signal.JAVA_TENSOR_ARITHMETIC));
		assertFalse(production("list.forEach(i->out.add(x.toDouble(i)));").contains(Signal.JAVA_TENSOR_ARITHMETIC));
	}

	/** Isolating by hand fires, including through a static import; asking whether to isolate does not. */
	@Test(timeout = 30000)
	public void manualIsolation() {
		assertTrue(production("return Process.isolated(reduction);").contains(Signal.MANUAL_ISOLATION));
		assertTrue(production("list.add(isolated(sum));").contains(Signal.MANUAL_ISOLATION));
		assertTrue(production("return sum.isolate();").contains(Signal.MANUAL_ISOLATION));
		assertFalse(production("if (isIsolationTarget(context)) return true;").contains(Signal.MANUAL_ISOLATION));
	}

	/** Instantiating a Features mixin fires; implementing it does not. */
	@Test(timeout = 30000)
	public void featuresInstance() {
		assertTrue(production("return CollectionFeatures.getInstance().add(a, b);").contains(Signal.FEATURES_INSTANCE));
		assertFalse(production("public class Mixer implements CollectionFeatures {").contains(Signal.FEATURES_INSTANCE));
	}

	/** A new class fires the parallel-type signal; an existing class with plain additions does not. */
	@Test(timeout = 30000)
	public void parallelType() {
		assertTrue(gate.evaluate(false, true, List.of("public class OrderingSegments {"), null)
				.contains(Signal.PARALLEL_TYPE));
		assertFalse(production("int count = 0;").contains(Signal.PARALLEL_TYPE));
	}

	/**
	 * An added method beside an existing method of the same or a nearly identical name fires; a
	 * method whose name resembles none of the class's other methods does not.
	 */
	@Test(timeout = 30000)
	public void parallelMethod() {
		String overloaded = String.join("\n",
				"class Ops {",
				"\tpublic Producer indexOfMax(Producer x) {",
				"\tpublic Producer indexOfMax(Producer x, int axis) {",
				"}");
		assertTrue(gate.evaluate(false, false,
				List.of("\tpublic Producer indexOfMax(Producer x, int axis) {"), overloaded)
				.contains(Signal.PARALLEL_METHOD));

		String similar = String.join("\n",
				"class Ops {",
				"\tpublic Producer indexOfMax(Producer x) {",
				"\tpublic Producer indicesOfMax(Producer x, int k) {",
				"}");
		assertTrue(gate.evaluate(false, false,
				List.of("\tpublic Producer indicesOfMax(Producer x, int k) {"), similar)
				.contains(Signal.PARALLEL_METHOD));

		String unrelated = String.join("\n",
				"class Ops {",
				"\tpublic Producer indexOfMax(Producer x) {",
				"\tpublic void close() {",
				"}");
		assertFalse(gate.evaluate(false, false, List.of("\tpublic void close() {"), unrelated)
				.contains(Signal.PARALLEL_METHOD));
	}

	/** An assumption, a disabling annotation or an environment-keyed return in a test fires; an assertion does not. */
	@Test(timeout = 30000)
	public void testSkip() {
		assertTrue(test("Assume.assumeTrue(\"Checkpoint not available\", Files.exists(path));")
				.contains(Signal.TEST_SKIP));
		assertTrue(test("assumeTrue(isGpuAvailable());").contains(Signal.TEST_SKIP));
		assertTrue(test("@Disabled").contains(Signal.TEST_SKIP));
		assertTrue(test("@TestProperties(knownIssue = true)").contains(Signal.TEST_SKIP));
		assertTrue(test("if (System.getenv(\"AR_LIBRARY\") == null) return;").contains(Signal.TEST_SKIP));
		assertFalse(test("assertTrue(Files.exists(path));").contains(Signal.TEST_SKIP));
	}

	/**
	 * An environment-keyed guard whose {@code return} sits on a later line fires, for both the
	 * environment and the system-property probe; a return outside such a guard, or beyond the gate's
	 * reach of it, does not.
	 */
	@Test(timeout = 30000)
	public void testSkipSplitAcrossLines() {
		assertTrue(test(
				"if (System.getenv(\"AR_LIBRARY\") == null) {",
				"    return;",
				"}").contains(Signal.TEST_SKIP));
		assertTrue(test(
				"if (SystemUtils.getProperty(\"AR_MODEL\") == null",
				"        || !Files.exists(path)) {",
				"    log(\"model missing\");",
				"    return;",
				"}").contains(Signal.TEST_SKIP));
		assertFalse(test(
				"String library = System.getenv(\"AR_LIBRARY\");",
				"return library;").contains(Signal.TEST_SKIP));
		assertFalse(test(
				"if (count == 0) {",
				"    return;",
				"}").contains(Signal.TEST_SKIP));
		assertFalse(test(
				"if (System.getenv(\"AR_LIBRARY\") != null) {",
				"    a();",
				"    b();",
				"    c();",
				"}",
				"return;").contains(Signal.TEST_SKIP));
	}

	/** A test source is checked only for skips: evaluation at the top of the call stack is not a signal. */
	@Test(timeout = 30000)
	public void testSourcesAreCheckedOnlyForSkips() {
		assertEquals(EnumSet.noneOf(Signal.class), test("PackedCollection out = model.forward(x).evaluate();"));
		assertFalse(production("Assume.assumeTrue(ready);").contains(Signal.TEST_SKIP));
	}

	/** Comments, javadoc and string literals are never read as code. */
	@Test(timeout = 30000)
	public void commentsAndStringsAreIgnored() {
		assertEquals(EnumSet.noneOf(Signal.class), production(
				"// we never call x.evaluate() here",
				" * Hardware.getLocalHardware().getDataContext() is not used",
				"log(\"Process.isolated(x) is forbidden\");"));
	}

	/**
	 * The rules a review must test are each signal's rules plus the always-applicable rule, and every
	 * rule a signal names exists in the shipped catalogue.
	 */
	@Test(timeout = 30000)
	public void signalRulesExistInTheCatalogue() {
		assertTrue(HpcRiskGate.rulesFor(EnumSet.noneOf(Signal.class)).isEmpty());
		Set<String> rules = HpcRiskGate.rulesFor(EnumSet.of(Signal.DEVICE_CHOICE));
		assertEquals(Set.of("no-device-choice", HpcRiskGate.ALWAYS_APPLICABLE_RULE), rules);

		HpcDesignRuleCatalogue catalogue = HpcDesignRuleCatalogue.load();
		assertEquals(20, catalogue.slugs().size());
		for (Signal signal : Signal.values()) {
			for (String rule : signal.rules()) {
				assertTrue(signal + " names a rule missing from the catalogue: " + rule,
						catalogue.slugs().contains(rule));
			}
		}
		assertTrue(catalogue.slugs().contains(HpcRiskGate.ALWAYS_APPLICABLE_RULE));
	}
}
