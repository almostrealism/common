/*
 * Copyright 2026 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.almostrealism.util;

import io.almostrealism.expression.Expression;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.scope.Scope;
import org.junit.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests for the parts of {@link CompilationMeasurement} that do not need a compiled workload:
 * the source statistics, the expression counts and fingerprint of hand-built scopes, the memory
 * figures derived from histograms, the summary line and {@link CompilationMeasurement#median}.
 */
public class CompilationMeasurementTest extends TestSuiteBase {

	/** Source statistics are the count, total and maximum length of the reported sources. */
	@Test(timeout = 10000)
	public void sourceStatistics() {
		CompilationMeasurement m = measurement("w", 2_000_000, List.of("abc", "", "abcdefg"));
		assertEquals(3, m.getKernels());
		assertEquals(10, m.getSourceChars());
		assertEquals(7, m.getMaxSourceChars());
		assertEquals(0, m.getTreeNodes());
		assertEquals(16, m.getFingerprint().length());
		assertTrue(m.summary(), m.summary().startsWith("measurement=w wallMs=2.0 "));
		assertTrue(m.summary(), m.summary().contains(" kernels=3 sourceChars=10 maxSourceChars=7 "));
	}

	/** A workload that compiled nothing reports zero kernels and a zero maximum. */
	@Test(timeout = 10000)
	public void noKernels() {
		CompilationMeasurement m = measurement("empty", 0, Collections.emptyList());
		assertEquals(0, m.getKernels());
		assertEquals(0, m.getMaxSourceChars());
	}

	/** Measurements with the same (empty) scope set share a fingerprint. */
	@Test(timeout = 10000)
	public void fingerprintIsStable() {
		assertEquals(measurement("a", 1, List.of("x")).getFingerprint(),
				measurement("b", 2, List.of("yy")).getFingerprint());
	}

	/** The median of an odd count is the middle value, independent of input order. */
	@Test(timeout = 10000)
	public void medianOdd() {
		List<CompilationMeasurement> ms = List.of(
				measurement("a", 30, List.of()), measurement("b", 10, List.of()),
				measurement("c", 20, List.of()));
		assertEquals(20, CompilationMeasurement.median(ms, CompilationMeasurement::getWallNanos));
	}

	/** The median of an even count is the lower of the two middle values. */
	@Test(timeout = 10000)
	public void medianEven() {
		List<CompilationMeasurement> ms = List.of(
				measurement("a", 40, List.of()), measurement("b", 10, List.of()),
				measurement("c", 30, List.of()), measurement("d", 20, List.of()));
		assertEquals(20, CompilationMeasurement.median(ms, CompilationMeasurement::getWallNanos));
	}

	/** The median of a single measurement is its value. */
	@Test(timeout = 10000)
	public void medianSingle() {
		assertEquals(5, CompilationMeasurement.median(List.of(measurement("a", 5, List.of())),
				CompilationMeasurement::getWallNanos));
	}

	/** The median of no measurements is undefined and fails rather than inventing a value. */
	@Test(timeout = 10000)
	public void medianEmpty() {
		try {
			CompilationMeasurement.median(Collections.emptyList(), CompilationMeasurement::getWallNanos);
			throw new AssertionError("median of no measurements returned a value");
		} catch (IndexOutOfBoundsException expected) {
			assertNotNull(expected.getMessage());
		}
	}

	/**
	 * A node shared by several assignments is counted once per position by the tree count and
	 * once in total by the distinct count, while an equal but separate node is a distinct object.
	 */
	@Test(timeout = 10000)
	public void distinctExpressionsCountSharedNodesOnce() {
		Expression<Double> shared = new StaticReference<>(Double.class, "y");
		Expression<Double> equalCopy = new StaticReference<>(Double.class, "y");

		Scope<Void> scope = new Scope<>("kernel");
		scope.assign(new StaticReference<>(Double.class, "a"), shared);
		scope.assign(new StaticReference<>(Double.class, "b"), shared);
		scope.assign(new StaticReference<>(Double.class, "c"), equalCopy);

		CompilationMeasurement m = new CompilationMeasurement("shared", 0, 0,
				List.of(scope), List.of("src"), null);
		assertEquals(6, m.getTreeNodes());
		assertEquals(5, m.getDistinctExpressions());
		assertTrue(m.summary(), m.summary().contains(" treeNodes=6 distinctExpressions=5 "));
	}

	/** An expression shared across two compiled scopes is counted once for the whole build. */
	@Test(timeout = 10000)
	public void distinctExpressionsSpanScopes() {
		Expression<Double> shared = new StaticReference<>(Double.class, "y");

		Scope<Void> first = new Scope<>("first");
		first.assign(new StaticReference<>(Double.class, "a"), shared);
		Scope<Void> second = new Scope<>("second");
		second.assign(new StaticReference<>(Double.class, "b"), shared);

		CompilationMeasurement m = new CompilationMeasurement("scopes", 0, 0,
				List.of(first, second), List.of("x", "y"), null);
		assertEquals(4, m.getTreeNodes());
		assertEquals(3, m.getDistinctExpressions());
	}

	/** The fingerprint depends on the scope signatures but not on the order they are reported in. */
	@Test(timeout = 10000)
	public void fingerprintFollowsSignaturesNotOrder() {
		Scope<Void> first = new Scope<>("first");
		Scope<Void> second = new Scope<>("second");
		Scope<Void> other = new Scope<>("other");

		String forward = scopes(first, second).getFingerprint();
		assertEquals(forward, scopes(second, first).getFingerprint());
		assertNotEquals(forward, scopes(first, other).getFingerprint());
		assertNotEquals(forward, scopes().getFingerprint());
	}

	/**
	 * The memory figures are the differences between the histograms after the build, and after the
	 * cache was emptied, and the one before it; a measurement without them reports none.
	 */
	@Test(timeout = 60000)
	public void memoryFiguresAreHistogramDifferences() {
		String expression = "io.almostrealism.expression.IntegerConstant";
		HeapHistogram before = histogram(expression, 10, 160, 1000);
		HeapHistogram after = histogram(expression, 110, 1760, 5000);
		HeapHistogram evicted = histogram(expression, 15, 240, 1200);

		CompilationMeasurement m = measurement("memory", 0, List.of());
		assertFalse(m.isMemoryMeasured());
		assertFalse(m.summary(), m.summary().contains("retainedExpressions="));

		HeapHighWaterMark peak = new HeapHighWaterMark();
		peak.close();
		m.setMemory(before, after, evicted, peak);

		assertTrue(m.isMemoryMeasured());
		assertEquals(100, m.getRetainedExpressions());
		assertEquals(1600, m.getRetainedExpressionBytes());
		assertEquals(4000 + 1600, m.getRetainedBytes());
		assertEquals(5, m.getEvictedExpressions());
		assertEquals(80, m.getEvictedExpressionBytes());
		assertEquals(200 + 80, m.getEvictedBytes());
		assertEquals(peak.getPeakUsedBytes(), m.getPeakUsedBytes());
		assertEquals(peak.getPeakLiveBytes(), m.getPeakLiveBytes());
		assertEquals(peak.getCollections(), m.getCollections());
		assertTrue(m.summary(), m.summary().endsWith(m.memorySummary()));
		assertTrue(m.summary(), m.summary().contains(" retainedExpressions=100 retainedExpressionBytes=1600 "));
		assertTrue(m.summary(), m.summary().contains(" evictedExpressions=5 "));
	}

	/**
	 * Builds a histogram holding one expression class and one byte-array row.
	 *
	 * @param expressionClass the expression class name
	 * @param instances       instances of the expression class
	 * @param expressionBytes shallow bytes of the expression class
	 * @param otherBytes      shallow bytes of the byte-array row
	 * @return the histogram
	 */
	private static HeapHistogram histogram(String expressionClass, long instances,
										   long expressionBytes, long otherBytes) {
		Map<String, Long> counts = new HashMap<>();
		Map<String, Long> sizes = new HashMap<>();
		counts.put(expressionClass, instances);
		sizes.put(expressionClass, expressionBytes);
		counts.put("[B", 1L);
		sizes.put("[B", otherBytes);
		return new HeapHistogram(counts, sizes);
	}

	/**
	 * Builds a measurement over the given scopes, with no sources and no output.
	 *
	 * @param scopes the compiled scopes
	 * @return the measurement
	 */
	private static CompilationMeasurement scopes(Scope<?>... scopes) {
		return new CompilationMeasurement("scopes", 0, 0, List.of(scopes), List.of(), null);
	}

	/**
	 * Builds a measurement with no scopes and no output.
	 *
	 * @param label   the label
	 * @param wall    the wall time, in nanoseconds
	 * @param sources the generated sources
	 * @return the measurement
	 */
	private static CompilationMeasurement measurement(String label, long wall, List<String> sources) {
		return new CompilationMeasurement(label, wall, 0, Collections.emptyList(), sources, null);
	}
}
