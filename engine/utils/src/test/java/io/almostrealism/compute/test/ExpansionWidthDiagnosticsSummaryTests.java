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

package io.almostrealism.compute.test;

import io.almostrealism.compute.ExpansionWidthTargetOptimization;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Collections;
import java.util.List;

/**
 * Tests for {@link ExpansionWidthTargetOptimization#diagnosticsSummary(List)}, which turns the
 * diagnostic lines the strategy writes into one summary of how often it was consulted and fired
 * and the widths and depths it saw.
 */
public class ExpansionWidthDiagnosticsSummaryTests extends TestSuiteBase {

	/** An empty diagnostics file summarizes to zero consultations and zero maxima. */
	@Test(timeout = 10000)
	public void emptyLines() {
		ExpansionWidthTargetOptimization strategy = new ExpansionWidthTargetOptimization(12);
		String summary = strategy.diagnosticsSummary(Collections.emptyList());
		assertTrue(summary, summary.contains(" depthLimit=12 "));
		assertTrue(summary, summary.contains(" consulted=0 "));
		assertTrue(summary, summary.contains(" fired=0 "));
		assertTrue(summary, summary.contains(" maxWidth=0 "));
		assertTrue(summary, summary.contains(" maxDepth=0 "));
		assertTrue(summary, summary.endsWith(" maxWidthPastDepthLimit=0"));
	}

	/**
	 * Counts fired consultations and takes the maxima of the parent's {@code ew} and
	 * {@code depth} fields, ignoring the per-child {@code ew} values inside the children list and
	 * the {@code ownEw} field.
	 */
	@Test(timeout = 10000)
	public void countsAndMaxima() {
		ExpansionWidthTargetOptimization strategy = new ExpansionWidthTargetOptimization(4);
		List<String> lines = List.of(
				line(3, 40, 999, true, 777),
				line(7, 10, 1, false, 888),
				line(5, 25, 2, false, 5000));
		String summary = strategy.diagnosticsSummary(lines);
		assertTrue(summary, summary.contains(" consulted=3 "));
		assertTrue(summary, summary.contains(" fired=1 "));
		assertTrue(summary, summary.contains(" maxWidth=40 "));
		assertTrue(summary, summary.contains(" maxDepth=7 "));
		assertTrue(summary, summary.endsWith(" maxWidthPastDepthLimit=25"));
	}

	/**
	 * The width past the depth limit considers only consultations strictly deeper than the limit,
	 * so a consultation at exactly the limit does not count.
	 */
	@Test(timeout = 10000)
	public void depthLimitIsExclusive() {
		ExpansionWidthTargetOptimization strategy = new ExpansionWidthTargetOptimization(6);
		String summary = strategy.diagnosticsSummary(List.of(line(6, 300, 1, false, 1)));
		assertTrue(summary, summary.contains(" maxWidth=300 "));
		assertTrue(summary, summary.endsWith(" maxWidthPastDepthLimit=0"));
	}

	/** A line missing the {@code ew} and {@code depth} fields contributes zero rather than failing. */
	@Test(timeout = 10000)
	public void missingFieldsCountAsZero() {
		ExpansionWidthTargetOptimization strategy = new ExpansionWidthTargetOptimization(0);
		String summary = strategy.diagnosticsSummary(List.of("[EW] parent=Foo fire=false"));
		assertTrue(summary, summary.contains(" consulted=1 "));
		assertTrue(summary, summary.contains(" fired=0 "));
		assertTrue(summary, summary.contains(" maxWidth=0 "));
		assertTrue(summary, summary.contains(" maxDepth=0 "));
	}

	/**
	 * Builds a diagnostic line in the format the strategy writes.
	 *
	 * @param depth    the parent context depth
	 * @param ew       the parent context expansion width
	 * @param ownEw    the parent's own expansion width
	 * @param fire     whether the strategy fired
	 * @param childEw  the expansion width reported for the single child
	 * @return the line
	 */
	private static String line(int depth, long ew, long ownEw, boolean fire, long childEw) {
		return "[EW] parent=Foo depth=" + depth + " ew=" + ew + " belowFloor=0 ownEw=" + ownEw
				+ " fire=" + fire + " children=[Bar(PP,par=16,ew=" + childEw + ")]";
	}
}
