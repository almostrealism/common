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

import org.junit.Test;

import java.util.Collections;
import java.util.List;

/**
 * Tests for the parts of {@link CompilationMeasurement} that do not need a compiled workload:
 * the source statistics, the summary line and {@link CompilationMeasurement#median}.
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
