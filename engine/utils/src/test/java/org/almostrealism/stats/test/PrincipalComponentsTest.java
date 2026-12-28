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

package org.almostrealism.stats.test;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.stats.PrincipalComponents;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Random;

/**
 * Verifies that {@link PrincipalComponents} finds the directions of greatest
 * variance in order, reports their variances, projects rows onto them, and gives
 * the same result every time it is fitted to the same rows.
 */
public class PrincipalComponentsTest extends TestSuiteBase {

	/** Tolerance for values computed in single precision. */
	private static final double TOLERANCE = 1e-3;

	/**
	 * Six rows offset by {@code (1, 1, 1, 1)} that spread {@code +-3} along the first
	 * axis, {@code +-2} along the second and {@code +-1} along the third, and not at
	 * all along the fourth.
	 *
	 * <p>The rows are written into a collection of their own, rather than a
	 * reshaped view of another, so that a test can release them with
	 * {@link PackedCollection#destroy()}.</p>
	 *
	 * @return the rows, shape {@code (6, 4)}, owned by the caller
	 */
	private static PackedCollection axisRows() {
		PackedCollection rows = new PackedCollection(6, 4);
		try (PackedCollection values = PackedCollection.of(
				4, 1, 1, 1, -2, 1, 1, 1,
				1, 3, 1, 1, 1, -1, 1, 1,
				1, 1, 2, 1, 1, 1, 0, 1)) {
			rows.setFrom(0, values);
		}
		return rows;
	}

	/**
	 * The components of rows spread along the coordinate axes are those axes, in
	 * order of spread, with the population variance along each.
	 */
	@Test(timeout = 120000)
	public void componentsAreTheAxesOfGreatestSpread() {
		double[] components;
		double[] variances;
		double[] mean;

		try (PackedCollection rows = axisRows();
			 PrincipalComponents pca = new PrincipalComponents(rows, 3)) {
			components = pca.getComponents().toArray();
			variances = pca.getVariances().toArray();
			mean = pca.getMean().toArray();
		}

		for (int c = 0; c < 3; c++) {
			for (int i = 0; i < 4; i++) {
				double expected = i == c ? 1.0 : 0.0;
				Assert.assertEquals("component " + c + " value " + i,
						expected, Math.abs(components[c * 4 + i]), TOLERANCE);
			}
		}

		Assert.assertEquals(18.0 / 6, variances[0], TOLERANCE);
		Assert.assertEquals(8.0 / 6, variances[1], TOLERANCE);
		Assert.assertEquals(2.0 / 6, variances[2], TOLERANCE);
		Assert.assertArrayEquals(new double[] { 1, 1, 1, 1 }, mean, TOLERANCE);
	}

	/**
	 * Projecting the fitted rows gives each row's offset from the mean along each
	 * component, up to the component's sign.
	 */
	@Test(timeout = 120000)
	public void projectionGivesOffsetsAlongComponents() {
		double[] coordinates;

		try (PackedCollection rows = axisRows();
			 PrincipalComponents pca = new PrincipalComponents(rows, 3);
			 PackedCollection projected = pca.project(cp(rows)).evaluate()) {
			coordinates = projected.toArray();
		}

		Assert.assertEquals(18, coordinates.length);
		Assert.assertEquals(3.0, Math.abs(coordinates[0]), TOLERANCE);
		Assert.assertEquals(0.0, coordinates[1], TOLERANCE);
		Assert.assertEquals(-coordinates[0], coordinates[3], TOLERANCE);
		Assert.assertEquals(2.0, Math.abs(coordinates[2 * 3 + 1]), TOLERANCE);
		Assert.assertEquals(1.0, Math.abs(coordinates[4 * 3 + 2]), TOLERANCE);
	}

	/**
	 * Rows whose variances differ by eight orders of magnitude, along directions
	 * that are not coordinate axes, still give every component with its own
	 * (non-negative) variance. Removing the first component by subtracting
	 * {@code lambda v v'} from the covariance would leave a residual whose rounding
	 * error, of the size of the first variance, swamps the remaining variances and
	 * can have negative eigenvalues; removing it from the rows does not.
	 */
	@Test(timeout = 120000)
	public void scaleSeparatedVariancesStayNonNegative() {
		double[] components;
		double[] variances;

		// +-1000 along (0.6, 0.8, 0, 0), +-1 along (-0.8, 0.6, 0, 0) and
		// +-0.1 along (0, 0, 0.6, 0.8)
		try (PackedCollection values = PackedCollection.of(
				600, 800, 0, 0, -600, -800, 0, 0,
				-0.8, 0.6, 0, 0, 0.8, -0.6, 0, 0,
				0, 0, 0.06, 0.08, 0, 0, -0.06, -0.08);
			 PackedCollection rows = new PackedCollection(6, 4)) {
			rows.setFrom(0, values);

			try (PrincipalComponents pca = new PrincipalComponents(rows, 3)) {
				components = pca.getComponents().toArray();
				variances = pca.getVariances().toArray();
			}
		}

		double[][] expected = {
				{ 0.6, 0.8, 0, 0 },
				{ -0.8, 0.6, 0, 0 },
				{ 0, 0, 0.6, 0.8 }
		};

		for (int c = 0; c < 3; c++) {
			double dot = 0;
			for (int i = 0; i < 4; i++) dot += expected[c][i] * components[c * 4 + i];
			Assert.assertEquals("component " + c + " direction", 1.0, Math.abs(dot), 1e-2);
			Assert.assertTrue("variance " + c + " is " + variances[c], variances[c] >= 0);
		}

		Assert.assertEquals(2e6 / 6, variances[0], 2e6 / 6 * TOLERANCE);
		Assert.assertEquals(2.0 / 6, variances[1], 2.0 / 6 * 1e-2);
		Assert.assertEquals(0.02 / 6, variances[2], 0.02 / 6 * 5e-2);
	}

	/** Fitting the same rows twice gives the same components, signs included. */
	@Test(timeout = 120000)
	public void fitIsDeterministic() {
		try (PackedCollection rows = new PackedCollection(12, 6).randFill(new Random(7));
			 PrincipalComponents first = new PrincipalComponents(rows, 3);
			 PrincipalComponents second = new PrincipalComponents(rows, 3)) {
			Assert.assertArrayEquals(first.getComponents().toArray(), second.getComponents().toArray(), 0.0);
		}
	}

	/**
	 * Rows with less spread than components requested give a zero component for
	 * the direction with no variance, rather than a value that is not a number.
	 */
	@Test(timeout = 120000)
	public void missingSpreadGivesZeroComponent() {
		double[] components;

		try (PackedCollection rows = new PackedCollection(2, 3)) {
			rows.setMem(0, 1.0);
			rows.setMem(3, -1.0);

			try (PrincipalComponents pca = new PrincipalComponents(rows, 2)) {
				components = pca.getComponents().toArray();
			}
		}

		Assert.assertEquals(1.0, Math.abs(components[0]), TOLERANCE);
		for (int i = 3; i < 6; i++) {
			Assert.assertFalse(Double.isNaN(components[i]));
			Assert.assertEquals(0.0, components[i], TOLERANCE);
		}
	}

	/** A fit needs at least one squaring per component; zero squarings are rejected. */
	@Test(timeout = 120000, expected = IllegalArgumentException.class)
	public void zeroSquaringsAreRejected() {
		try (PackedCollection rows = axisRows()) {
			new PrincipalComponents(rows, 2, 0);
		}
	}

	/**
	 * Destroying a fit releases what it owns without touching the rows it was
	 * fitted to.
	 */
	@Test(timeout = 120000)
	public void destroyReleasesTheFitButNotTheRows() {
		PackedCollection rows = axisRows();
		PrincipalComponents pca = new PrincipalComponents(rows, 1);
		Assert.assertEquals(1, pca.getCount());
		Assert.assertEquals(1.0, Math.abs(pca.getComponents().toArray()[0]), TOLERANCE);

		pca.destroy();

		Assert.assertNull(pca.getMean());
		Assert.assertNull(pca.getComponents());
		Assert.assertNull(pca.getVariances());
		Assert.assertEquals(4.0, rows.toArray()[0], 0.0);
		rows.destroy();
	}
}
