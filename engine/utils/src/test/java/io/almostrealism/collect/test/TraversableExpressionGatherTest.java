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

package io.almostrealism.collect.test;

import io.almostrealism.code.ExpressionFeatures;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.InstanceReference;
import io.almostrealism.expression.Mask;
import io.almostrealism.scope.ScopeSettings;
import io.almostrealism.scope.Variable;
import io.almostrealism.sequence.DefaultIndex;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Map;
import java.util.TreeMap;

/**
 * Verifies the guard of the gather analysis in
 * {@link TraversableExpression#uniqueNonZeroOffset}: a traversable expression whose
 * value has no symbolic form ({@link TraversableExpression#getValueAt(Expression)
 * getValueAt} returns {@code null}, as a reshape of a non-traversable producer does)
 * or is only a reference to a variable declines the analysis, while one with a
 * symbolic value is analysed entry by entry.
 */
public class TraversableExpressionGatherTest extends TestSuiteBase implements ExpressionFeatures {

	/** Number of rows of the overlapping sums: the frames of a long output window. */
	private static final int ROWS = 8192;

	/** Number of columns of the overlapping sums: the items summed into every frame. */
	private static final int COLUMNS = 512;

	/** The most time the fastest analysis of an overlapping sum may take, in milliseconds. */
	private static final double LIMIT_MILLIS = 15.0;

	/** Row (global) index of the analysed gather. */
	private final DefaultIndex global = new DefaultIndex("gatherGlobal", 3);

	/** Column (local) index of the analysed gather. */
	private final DefaultIndex local = new DefaultIndex("gatherLocal", 3);

	/**
	 * The flat target position of each (global, local) pair, which visits every entry of
	 * a 3x3 matrix once, so that no column is the same for all rows.
	 *
	 * @return {@code global * 3 + local}
	 */
	private Expression<?> target() {
		return global.multiply(3).add(local);
	}

	/**
	 * A traversable expression without a symbolic value declines the analysis rather
	 * than failing on the missing value.
	 */
	@Test(timeout = 30000)
	public void missingValueDeclines() {
		TraversableExpression<Double> deferred = index -> null;
		Assert.assertNull(deferred.uniqueNonZeroOffset(global, local, target()));
	}

	/**
	 * A traversable expression whose value is a reference to a variable has no
	 * per-entry structure to analyse, so no offset is produced.
	 */
	@Test(timeout = 30000)
	public void variableReferenceDeclines() {
		Variable<Double, ?> variable = new Variable<>("gatherValue", Double.class);
		TraversableExpression<Double> reference = index -> new InstanceReference<>(variable);

		Assert.assertNull(reference.uniqueNonZeroOffset(global, local, target()));
	}

	/**
	 * A sum over many columns that overlap has no single contributor, and the analysis says so
	 * from a few rows rather than from every entry of the matrix, whether the overlap is known
	 * from the indices alone, from indices gating data, or not known at all. Read in full, the
	 * matrix takes about 250 ms where the overlap is known and 28 ms where it is not.
	 */
	@Test(timeout = 120000)
	public void overlappingColumnsDeclineFromAFewRows() {
		DefaultIndex row = new DefaultIndex("overlapRow", ROWS);
		DefaultIndex column = new DefaultIndex("overlapColumn", COLUMNS);
		Expression<?> target = row.multiply(COLUMNS).add(column);
		Variable<Double, ?> data = new Variable<>("overlapData", Double.class);

		// Column c covers the rows from 8 * c on, so all but the first few rows overlap
		TraversableExpression<Double> placed = index -> conditional(
				index.divide(COLUMNS).greaterThanOrEqual(index.imod(COLUMNS).multiply(8)), e(1.0), e(0.0));
		TraversableExpression<Double> gated = index -> conditional(
				index.divide(COLUMNS).greaterThanOrEqual(index.imod(COLUMNS).multiply(8)),
				new InstanceReference<>(data), e(0.0));
		TraversableExpression<Double> unknown = index ->
				(Expression) index.toDouble().multiply(new InstanceReference<>(data));

		for (Map.Entry<String, TraversableExpression<Double>> pattern : new TreeMap<>(
				Map.of("placed", placed, "gated", gated, "unknown", unknown)).entrySet()) {
			double fastest = Double.MAX_VALUE;
			for (int pass = 0; pass < 5; pass++) {
				long start = System.nanoTime();
				Assert.assertNull(pattern.getKey(), pattern.getValue().uniqueNonZeroOffset(row, column, target));
				fastest = Math.min(fastest, (System.nanoTime() - start) / 1e6);
			}

			log("pattern=" + pattern.getKey() + " analysisMillis=" + fastest);
			Assert.assertTrue(pattern.getKey() + " took " + fastest + " ms", fastest < LIMIT_MILLIS);
		}
	}

	/**
	 * Overlap found in a few rows is only a shortcut: a value whose rows each have one non-zero
	 * entry is still collapsed when data is masked, and one that overlaps only in a row that is
	 * not among those read is still declined by the full analysis.
	 */
	@Test(timeout = 30000)
	public void overlapOutsideTheRowsReadIsStillDeclined() {
		DefaultIndex row = new DefaultIndex("sparseRow", 8);
		DefaultIndex column = new DefaultIndex("sparseColumn", 8);
		Expression<?> target = row.multiply(8).add(column);

		TraversableExpression<Double> diagonal = index ->
				conditional(index.imod(9).eq(0), e(1.0), e(0.0));
		TraversableExpression<Double> overlapping = index ->
				conditional(index.eq(17), e(1.0), conditional(index.imod(9).eq(0), e(1.0), e(0.0)));

		Assert.assertFalse(overlapping.hasOverlappingValues(row, column, target));
		Assert.assertNull(overlapping.uniqueNonZeroOffset(row, column, target));

		Expression<?> offset = diagonal.uniqueNonZeroOffset(row, column, target);
		for (int i = 0; i < 8; i++) {
			Assert.assertEquals(i, offset.withIndex(row, i).simplify().intValue().getAsInt());
		}
	}

	/**
	 * Unknown data scaled by a diagonal mask is zero off the diagonal, so the overlap probe does
	 * not count those entries as non-zero and leaves the decision to the full analysis, while the
	 * same data scaled by a mask that admits two columns of every row is found to overlap.
	 */
	@Test(timeout = 30000)
	public void scaledByMaskOverlapsOnlyWhereTheMaskDoes() {
		DefaultIndex row = new DefaultIndex("scaledRow", 8);
		DefaultIndex column = new DefaultIndex("scaledColumn", 8);
		Expression<?> target = row.multiply(8).add(column);
		Variable<Double, ?> data = new Variable<>("scaledData", Double.class);

		TraversableExpression<Double> diagonal = index -> (Expression) new InstanceReference<>(data)
				.multiply(conditional(index.imod(9).eq(0), e(1.0), e(0.0)));
		TraversableExpression<Double> band = index -> (Expression) new InstanceReference<>(data)
				.multiply(conditional(index.imod(8).lessThan(2), e(1.0), e(0.0)));

		Assert.assertFalse(diagonal.hasOverlappingValues(row, column, target));
		Assert.assertTrue(band.hasOverlappingValues(row, column, target));
		Assert.assertNull(band.uniqueNonZeroOffset(row, column, target));
	}

	/**
	 * A mask whose guard depends on unknown data is still known to be zero wherever its masked
	 * value is, so the overlap probe counts only the columns whose masked value is non-zero.
	 */
	@Test(timeout = 30000)
	public void unknownGuardOverlapsOnlyWhereTheMaskedValueDoes() {
		DefaultIndex row = new DefaultIndex("guardedRow", 8);
		DefaultIndex column = new DefaultIndex("guardedColumn", 8);
		Expression<?> target = row.multiply(8).add(column);
		Expression<Boolean> guard = new InstanceReference<>(
				new Variable<>("guardData", Double.class)).greaterThan(e(0.5));

		TraversableExpression<Double> lastColumn = index -> (Expression)
				conditional(guard, index.imod(8).divide(7), e(0));
		TraversableExpression<Double> allButFirst = index -> (Expression)
				conditional(guard, index.imod(8), e(0));

		Assert.assertTrue(lastColumn.getValueAt(target) instanceof Mask);
		Assert.assertFalse(lastColumn.hasOverlappingValues(row, column, target));
		Assert.assertTrue(allButFirst.hasOverlappingValues(row, column, target));
		Assert.assertNull(allButFirst.uniqueNonZeroOffset(row, column, target));
	}

	/**
	 * The overlap probe reads a value along every path through its tree, so a value that
	 * shares its subexpressions down a deep chain is not read once its node count, which
	 * counts those paths, exceeds {@link ScopeSettings#maxGatherAnalysisNodes}: the probe
	 * answers {@code false} at once. The same overlap in a value within the bound is found.
	 */
	@Test(timeout = 60000)
	public void deepSharedValueIsNotProbed() {
		DefaultIndex row = new DefaultIndex("deepRow", 64);
		DefaultIndex column = new DefaultIndex("deepColumn", 64);
		Expression<?> target = row.multiply(64).add(column);

		TraversableExpression<Double> shallow = index -> (Expression) index.toDouble().add(e(1.0));
		Assert.assertTrue(shallow.hasOverlappingValues(row, column, target));

		TraversableExpression<Double> deep = index -> {
			Expression<?> value = index.toDouble().add(e(1.0));
			for (int level = 0; level < 16; level++) {
				value = value.add(value.multiply(e(0.5)));
			}

			return (Expression) value;
		};

		int nodes = deep.getValueAt(target).countNodes();
		log("deepValueNodes=" + nodes);
		Assert.assertTrue("value has " + nodes + " nodes", nodes > ScopeSettings.maxGatherAnalysisNodes);

		long start = System.nanoTime();
		Assert.assertFalse(deep.hasOverlappingValues(row, column, target));
		double millis = (System.nanoTime() - start) / 1e6;
		log("deepProbeMillis=" + millis);
		Assert.assertTrue("probe took " + millis + " ms", millis < 1000);
	}

	/**
	 * A symbolic value that is non-zero only where the flat position is a multiple of
	 * four (the diagonal of the 3x3 matrix) yields the column of that single non-zero
	 * entry for every row.
	 */
	@Test(timeout = 30000)
	public void symbolicValueIsAnalysed() {
		TraversableExpression<Double> diagonal = index ->
				conditional(index.imod(4).eq(0), e(1.0), e(0.0));

		Expression<?> offset = diagonal.uniqueNonZeroOffset(global, local, target());
		Assert.assertNotNull("each row has exactly one non-zero entry", offset);

		for (int row = 0; row < 3; row++) {
			Assert.assertEquals("offset of row " + row, row,
					offset.withIndex(global, row).simplify().intValue().getAsInt());
		}
	}
}
