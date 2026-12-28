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

package org.almostrealism.audio;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies that {@link BatchedSourceRows#prepare(int)} leaves every row a dispatch does not
 * write reading as zero, while zeroing only the rows that may hold data: whatever an earlier
 * dispatch wrote is gone once the next dispatch is prepared, however many notes either had, and
 * rows no dispatch has written since the last clear are left alone.
 */
public class BatchedSourceRowsTest extends TestSuiteBase {

	/** Source layers per note. */
	private static final int LAYERS = 3;

	/** Rows (notes) in each layer's buffer. */
	private static final int ROWS = 16;

	/** Elements in each row. */
	private static final int SOURCE_LENGTH = 64;

	/**
	 * A first preparation zeroes every row, whatever the buffers held when allocated; later
	 * preparations zero the rows written since, so a dispatch of fewer notes than the last one
	 * still reads silence in the rows it does not write, including the unwritten tail of a row.
	 */
	@Test(timeout = 60000)
	public void prepareZeroesEveryRowWrittenSinceTheLastClear() {
		BatchedSourceRows rows = new BatchedSourceRows("testSourcesClear", LAYERS, ROWS, SOURCE_LENGTH);

		try {
			fillNonZero(rows.getLayers());
			rows.prepare(5);
			assertZeroFrom("first preparation", rows.getLayers(), 0);

			writeRows(rows.getLayers(), 5);
			rows.prepare(2);
			assertZeroFrom("fewer notes than the last dispatch", rows.getLayers(), 0);

			writeRows(rows.getLayers(), 2);
			rows.prepare(ROWS);
			assertZeroFrom("every row", rows.getLayers(), 0);

			writeRows(rows.getLayers(), ROWS);
			rows.prepare(0);
			assertZeroFrom("no notes", rows.getLayers(), 0);
		} finally {
			rows.destroy();
		}
	}

	/**
	 * Rows beyond those written since the last clear are not zeroed again, which is the point of
	 * tracking them: an element written behind the record's back past those rows survives a
	 * preparation for fewer notes, and a full {@link BatchedSourceRows#clear()} removes it.
	 */
	@Test(timeout = 60000)
	public void prepareLeavesRowsBeyondThoseWrittenAlone() {
		BatchedSourceRows rows = new BatchedSourceRows("testSourcesClear", LAYERS, ROWS, SOURCE_LENGTH);

		try {
			rows.clear();
			fillNonZero(rows.getLayers());
			rows.prepare(3);

			int untouched = 4 * SOURCE_LENGTH;
			assertZeroBelow("prepared rows", rows.getLayers(), untouched);
			for (PackedCollection layer : rows.getLayers()) {
				Assert.assertNotEquals("rows beyond the cleared extent were zeroed",
						0.0, layer.toDouble(untouched), 0.0);
			}

			rows.clear();
			assertZeroFrom("full clear", rows.getLayers(), 0);
		} finally {
			rows.destroy();
		}
	}

	/**
	 * A preparation for more notes than there are rows is refused.
	 */
	@Test(timeout = 60000)
	public void prepareRefusesMoreNotesThanRows() {
		BatchedSourceRows rows = new BatchedSourceRows("testSourcesClear", LAYERS, ROWS, SOURCE_LENGTH);

		try {
			rows.prepare(ROWS + 1);
			Assert.fail("a preparation for more notes than rows was accepted");
		} catch (IllegalArgumentException expected) {
			log("refused: " + expected.getMessage());
		} finally {
			rows.destroy();
		}
	}

	/** Fills every element of every buffer with a non-zero value. */
	private void fillNonZero(PackedCollection[] buffers) {
		for (PackedCollection buffer : buffers) {
			integers(0, buffer.getMemLength()).mod(7.0).add(1.0)
					.into(buffer.traverseEach()).evaluate();
		}
	}

	/** Writes a non-zero value into the first half of each of the leading {@code count} rows. */
	private void writeRows(PackedCollection[] buffers, int count) {
		for (PackedCollection buffer : buffers) {
			for (int r = 0; r < count; r++) {
				PackedCollection half = buffer.range(shape(SOURCE_LENGTH / 2), r * SOURCE_LENGTH);
				c(1.0).repeat(SOURCE_LENGTH / 2).into(half.traverseEach()).evaluate();
			}
		}
	}

	/** Asserts that every element of every buffer from {@code start} on is zero. */
	private void assertZeroFrom(String label, PackedCollection[] buffers, int start) {
		for (int b = 0; b < buffers.length; b++) {
			double[] data = buffers[b].toArray(0, buffers[b].getMemLength());
			for (int i = start; i < data.length; i++) {
				Assert.assertEquals(label + ": layer " + b + " element " + i + " not zero",
						0.0, data[i], 0.0);
			}
		}
	}

	/** Asserts that every element of every buffer below {@code end} is zero. */
	private void assertZeroBelow(String label, PackedCollection[] buffers, int end) {
		for (int b = 0; b < buffers.length; b++) {
			double[] data = buffers[b].toArray(0, end);
			for (int i = 0; i < end; i++) {
				Assert.assertEquals(label + ": layer " + b + " element " + i + " not zero",
						0.0, data[i], 0.0);
			}
		}
	}
}
