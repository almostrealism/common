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

package org.almostrealism.color.test;

import org.almostrealism.color.RGB;
import org.almostrealism.color.buffer.ArrayColorBuffer;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests the interpolated lookup of {@link ArrayColorBuffer#getColorAt(double, double, boolean)}:
 * the buffer is indexed {@code [column][row]}, a sample is the average of the cell it falls in
 * and its eight neighbours, each weighted by the inverse square of the distance from the sample
 * to the neighbour's centre.
 */
public class ArrayColorBufferTest extends TestSuiteBase {
	/**
	 * The tolerance for comparing colour channels. {@link RGB} channels are stored at the
	 * hardware precision, so under FP32 each channel of the weighted average carries rounding
	 * in the last place; the tolerance is never tighter than the strict machine epsilon of
	 * that precision.
	 */
	private static final double TOLERANCE =
			Math.max(1e-9, Hardware.getLocalHardware().getPrecision().epsilon(true));

	/**
	 * Returns a buffer of the given size with every cell set to the same colour.
	 *
	 * @param w     the number of columns
	 * @param h     the number of rows
	 * @param color the colour, as red, green and blue
	 * @return the buffer
	 */
	private ArrayColorBuffer uniform(int w, int h, double[] color) {
		ArrayColorBuffer buffer = new ArrayColorBuffer();
		buffer.setColorBufferSize(w, h, 1.0);

		for (int i = 0; i < w; i++) {
			for (int j = 0; j < h; j++) {
				buffer.addColor((i + 0.5) / w, (j + 0.5) / h, true, new RGB(color[0], color[1], color[2]));
			}
		}

		return buffer;
	}

	/**
	 * Asserts the channels of a colour.
	 *
	 * @param expected the expected red, green and blue
	 * @param actual   the colour
	 */
	private void assertColor(double[] expected, RGB actual) {
		Assert.assertEquals(expected[0], actual.getRed(), TOLERANCE);
		Assert.assertEquals(expected[1], actual.getGreen(), TOLERANCE);
		Assert.assertEquals(expected[2], actual.getBlue(), TOLERANCE);
	}

	/**
	 * In a buffer four columns wide and two rows tall, the sample (0.3, 0.9) falls in column 1 of
	 * the last row (row 1), which has no row below it. Every cell holds the same colour, so any
	 * weighted average of them is that colour.
	 */
	@Test(timeout = 30000)
	public void sampleInLastRowOfWideBuffer() {
		double[] color = {0.2, 0.4, 0.6};
		assertColor(color, uniform(4, 2, color).getColorAt(0.3, 0.9, true));
	}

	/**
	 * A sample left of the buffer, at u = -0.3 (column -1.2 of four), is clamped to column 0,
	 * just as a sample right of it is clamped to the last column. Every cell holds the same
	 * colour, so the result is that colour.
	 */
	@Test(timeout = 30000)
	public void sampleOutsideBufferIsClamped() {
		double[] color = {0.2, 0.4, 0.6};
		ArrayColorBuffer buffer = uniform(4, 2, color);

		assertColor(color, buffer.getColorAt(-0.3, 0.3, true));
		assertColor(color, buffer.getColorAt(0.3, -0.3, true));
		assertColor(color, buffer.getColorAt(1.3, 0.3, true));
	}

	/**
	 * In a two-by-two buffer the centre of cell (0, 0) is (0.25, 0.25). The sample there is at
	 * distance zero from that cell, whose inverse-square weight dominates every other, so the
	 * result is exactly that cell's colour.
	 */
	@Test(timeout = 30000)
	public void sampleAtCellCentreIsThatCell() {
		ArrayColorBuffer buffer = new ArrayColorBuffer();
		buffer.setColorBufferSize(2, 2, 1.0);
		buffer.addColor(0.25, 0.25, true, new RGB(1.0, 0.0, 0.0));
		buffer.addColor(0.75, 0.25, true, new RGB(0.0, 1.0, 0.0));
		buffer.addColor(0.25, 0.75, true, new RGB(0.0, 0.0, 1.0));
		buffer.addColor(0.75, 0.75, true, new RGB(1.0, 1.0, 1.0));

		assertColor(new double[] {1.0, 0.0, 0.0}, buffer.getColorAt(0.25, 0.25, true));
	}

	/**
	 * A buffer one column wide and three rows tall holds red, green and blue in rows 0, 1 and 2,
	 * whose centres are at v = 2/12, 6/12 and 10/12. The sample v = 7/12 is in row 1, 1/12 below
	 * its centre, so its distances to the three centres are 5/12, 1/12 and 3/12, and the inverse
	 * square weights are 144/25 = 5.76, 144 and 16, totalling 165.76. The nearer row 2 (blue)
	 * must therefore weigh more than row 0 (red).
	 */
	@Test(timeout = 30000)
	public void verticalNeighboursWeightedByDistance() {
		ArrayColorBuffer buffer = new ArrayColorBuffer();
		buffer.setColorBufferSize(1, 3, 1.0);
		buffer.addColor(0.5, 2.0 / 12, true, new RGB(1.0, 0.0, 0.0));
		buffer.addColor(0.5, 6.0 / 12, true, new RGB(0.0, 1.0, 0.0));
		buffer.addColor(0.5, 10.0 / 12, true, new RGB(0.0, 0.0, 1.0));

		double total = 5.76 + 144.0 + 16.0;
		assertColor(new double[] {5.76 / total, 144.0 / total, 16.0 / total},
				buffer.getColorAt(0.5, 7.0 / 12, true));
	}

	/**
	 * In a buffer three columns wide and two rows tall, the sample (0.4, 0.3) falls in cell
	 * (1, 0), so all six cells are its neighbours, including the three of the row below it.
	 * Each cell holds a different colour, and the result must be the average of them weighted
	 * by the inverse square of the distance from the sample to each cell's centre.
	 */
	@Test(timeout = 30000)
	public void neighboursInBothAxesWeightedByDistance() {
		int w = 3;
		int h = 2;
		double u = 0.4;
		double v = 0.3;
		double[][][] colors = {
				{{1.0, 0.0, 0.0}, {0.0, 1.0, 0.0}},
				{{0.0, 0.0, 1.0}, {1.0, 1.0, 0.0}},
				{{0.0, 1.0, 1.0}, {1.0, 0.0, 1.0}}
		};

		ArrayColorBuffer buffer = new ArrayColorBuffer();
		buffer.setColorBufferSize(w, h, 1.0);

		double[] expected = new double[3];
		double total = 0.0;

		for (int i = 0; i < w; i++) {
			for (int j = 0; j < h; j++) {
				double cu = (i + 0.5) / w;
				double cv = (j + 0.5) / h;
				buffer.addColor(cu, cv, true, new RGB(colors[i][j][0], colors[i][j][1], colors[i][j][2]));

				double weight = 1.0 / ((u - cu) * (u - cu) + (v - cv) * (v - cv));
				total += weight;

				for (int k = 0; k < 3; k++) {
					expected[k] += weight * colors[i][j][k];
				}
			}
		}

		for (int k = 0; k < 3; k++) {
			expected[k] /= total;
		}

		assertColor(expected, buffer.getColorAt(u, v, true));
	}
}
