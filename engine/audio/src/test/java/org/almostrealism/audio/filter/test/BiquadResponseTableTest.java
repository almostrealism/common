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

package org.almostrealism.audio.filter.test;

import io.almostrealism.compute.Process;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.audio.filter.AudioPassFilter;
import org.almostrealism.audio.filter.BiquadResponseTable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies the row selection of {@link BiquadResponseTable#rows}: each cutoff of a bank selects
 * the row of {@link BiquadResponseTable#tabulate()} for its nearest log-spaced bin, in bank
 * order, including the bottom and top bins at the table's range bounds; and that the instance
 * builds its response-table producer once and shares it across gathers.
 */
public class BiquadResponseTableTest extends TestSuiteBase {
	/** Audio sample rate in Hz. */
	private static final int SAMPLE_RATE = 44100;

	/** FIR taps per response; small, since the selection does not depend on the tap count. */
	private static final int TAPS = 9;

	/** Resonance of the tables under test. */
	private static final double RESONANCE = 0.1;

	/** Tolerance for a gathered value compared with the value it was gathered from. */
	private static final double EPS = 1e-9;

	/**
	 * The cutoffs of the bank, as {@link #cutoffs()} allocates them: the range minimum, an
	 * interior cutoff and the range maximum.
	 */
	private static final double[] CUTOFFS = { AudioPassFilter.MIN_FREQUENCY, 1000.0, 20000.0 };

	/**
	 * At a production tap count the table exceeds the constant-isolation threshold, so the gather
	 * over the response-table producer is isolated and compiled rather than inlined per gathered
	 * element (which would overflow the native compiler). The gathered rows still match the table.
	 */
	@Test(timeout = 120_000)
	public void productionTapCountGatherIsIsolated() {
		int taps = 41;
		BiquadResponseTable table = new BiquadResponseTable(SAMPLE_RATE, taps, RESONANCE, true);
		try (PackedCollection reference = table.tabulate().evaluate();
			 PackedCollection cutoffs = cutoffs();
			 PackedCollection rows = table.rows(cp(cutoffs)).evaluate()) {
			Assert.assertEquals(CUTOFFS.length * taps, rows.getShape().getTotalSize());
			for (int i = 0; i < CUTOFFS.length; i++) {
				int b = bin(CUTOFFS[i]);
				for (int t = 0; t < taps; t++) {
					Assert.assertEquals("row " + i + " tap " + t,
							reference.toDouble(b * taps + t), rows.toDouble(i * taps + t), EPS);
				}
			}
		}
	}

	/**
	 * Reproduces the compile path {@code MixdownManagerPdslAdapter}'s automation refresh takes: a
	 * gather over the response table assigned into a slot inside an {@link OperationList} that is
	 * compiled through the unoptimized {@link OperationList#get()} rather than {@code evaluate()}.
	 * That list does not optimize its members, so the gather assignment is wrapped in
	 * {@link Process#optimized} to isolate the constant table before it is compiled, exactly as the
	 * adapter does. At a production tap count the table exceeds the isolation threshold; without the
	 * per-assignment optimization the closed form would inline per gathered element and overflow the
	 * native compiler. The slot still holds the rows the bank selects.
	 */
	@Test(timeout = 120_000)
	public void unoptimizedListGatherIsIsolatedWhenAssignmentOptimized() {
		int taps = 41;
		BiquadResponseTable table = new BiquadResponseTable(SAMPLE_RATE, taps, RESONANCE, true);
		try (PackedCollection reference = table.tabulate().evaluate();
			 PackedCollection cutoffs = cutoffs();
			 PackedCollection rows = new PackedCollection(shape(CUTOFFS.length, taps))) {
			OperationList refresh = new OperationList("Unoptimized Gather Refresh");
			refresh.add(Process.optimized(a(CUTOFFS.length * taps, cp(rows), table.rows(cp(cutoffs)))));
			Destroyable.runOnce(refresh.get());

			for (int i = 0; i < CUTOFFS.length; i++) {
				int b = bin(CUTOFFS[i]);
				for (int t = 0; t < taps; t++) {
					Assert.assertEquals("row " + i + " tap " + t,
							reference.toDouble(b * taps + t), rows.toDouble(i * taps + t), EPS);
				}
			}
		}
	}

	/** Each cutoff of a high-pass bank selects its own nearest-bin row, in order. */
	@Test(timeout = 120_000)
	public void highPassRowsSelectNearestBins() {
		assertRowsSelectNearestBins(true);
	}

	/** Each cutoff of a low-pass bank selects its own nearest-bin row, in order. */
	@Test(timeout = 120_000)
	public void lowPassRowsSelectNearestBins() {
		assertRowsSelectNearestBins(false);
	}

	/**
	 * {@link BiquadResponseTable#tabulate()} builds the response-table producer once and returns
	 * that same instance on every call, and repeated {@link BiquadResponseTable#rows} gathers over
	 * the same instance keep selecting the correct rows — the producer is reusable, not consumed.
	 */
	@Test(timeout = 120_000)
	public void tabulateIsSharedAcrossGathers() {
		BiquadResponseTable table = new BiquadResponseTable(SAMPLE_RATE, TAPS, RESONANCE, true);
		Assert.assertSame("tabulate must build one shared producer", table.tabulate(), table.tabulate());
		try (PackedCollection reference = table.tabulate().evaluate();
			 PackedCollection cutoffs = cutoffs()) {
			try (PackedCollection first = table.rows(cp(cutoffs)).evaluate()) {
				assertSelected(first, reference);
			}
			try (PackedCollection second = table.rows(cp(cutoffs)).evaluate()) {
				assertSelected(second, reference);
			}
		}
	}

	/**
	 * Asserts that the bank of {@link #CUTOFFS} selects the expected rows of one design's table.
	 *
	 * @param high {@code true} for the high-pass design, {@code false} for low-pass
	 */
	private void assertRowsSelectNearestBins(boolean high) {
		BiquadResponseTable table = new BiquadResponseTable(SAMPLE_RATE, TAPS, RESONANCE, high);
		try (PackedCollection reference = table.tabulate().evaluate();
			 PackedCollection cutoffs = cutoffs();
			 PackedCollection rows = table.rows(cp(cutoffs)).evaluate()) {
			Assert.assertEquals(CUTOFFS.length * TAPS, rows.getShape().getTotalSize());
			assertSelected(rows, reference);
		}
	}

	/**
	 * Asserts that row {@code i} of {@code rows} equals the reference row for the bin nearest
	 * {@code CUTOFFS[i]}, and that the bins at the range bounds are the first and last.
	 *
	 * @param rows      the gathered {@code [CUTOFFS.length, TAPS]} rows
	 * @param reference the tabulated {@code [BINS, TAPS]} table
	 */
	private static void assertSelected(PackedCollection rows, PackedCollection reference) {
		int[] bins = new int[CUTOFFS.length];
		for (int i = 0; i < CUTOFFS.length; i++) {
			bins[i] = bin(CUTOFFS[i]);
		}
		Assert.assertEquals("the range minimum selects the first bin", 0, bins[0]);
		Assert.assertEquals("the range maximum selects the last bin",
				BiquadResponseTable.BINS - 1, bins[CUTOFFS.length - 1]);

		for (int i = 0; i < CUTOFFS.length; i++) {
			for (int t = 0; t < TAPS; t++) {
				Assert.assertEquals("row " + i + " (cutoff " + CUTOFFS[i] + " Hz, bin " + bins[i]
								+ ") tap " + t,
						reference.toDouble(bins[i] * TAPS + t), rows.toDouble(i * TAPS + t), EPS);
			}
		}

		for (int t = 0; t < TAPS; t++) {
			if (Math.abs(rows.toDouble(t) - rows.toDouble(TAPS + t)) > 1e-6) return;
		}
		Assert.fail("the first two cutoffs gathered identical rows, so a misordered gather"
				+ " would not be detected");
	}

	/**
	 * Returns the nearest log-spaced bin of a cutoff, computed on the host.
	 *
	 * @param cutoff the cutoff in Hz
	 * @return the bin index
	 */
	private static int bin(double cutoff) {
		double scale = (BiquadResponseTable.BINS - 1)
				/ Math.log(20000.0 / AudioPassFilter.MIN_FREQUENCY);
		return (int) Math.floor(scale * Math.log(cutoff / AudioPassFilter.MIN_FREQUENCY) + 0.5);
	}

	/**
	 * Allocates the {@link #CUTOFFS} bank.
	 *
	 * @return a shape-{@code [CUTOFFS.length]} collection of the cutoffs
	 */
	private static PackedCollection cutoffs() {
		return PackedCollection.of(AudioPassFilter.MIN_FREQUENCY, 1000.0, 20000.0);
	}
}
