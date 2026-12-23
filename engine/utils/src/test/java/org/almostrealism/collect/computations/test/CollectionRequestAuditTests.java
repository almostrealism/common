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

package org.almostrealism.collect.computations.test;

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.stats.DistributionFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Evidence for the audit of collection API requests that can be expressed by more than one
 * method, recorded in {@code docs/internals/collection-request-audit.md}.
 *
 * <p>Each pair of methods that asks for the same thing is compiled with
 * {@link #assertSameProgram}. The pairs that already build one computation are asserted to.
 * The pairs that build different programs are the audit's findings: each is shown to be
 * rejected by {@link #assertSameProgram}, which records that the inconsistency exists. When a
 * finding is fixed by making one method dispatch to the other, its test here is changed to
 * assert the same program, and the audit document is updated.</p>
 */
public class CollectionRequestAuditTests extends TestSuiteBase implements DistributionFeatures {

	/** {@code x.max()} is {@code max(x)}. */
	@Test(timeout = 60000)
	public void instanceMaxIsMax() {
		PackedCollection x = values();
		assertSameProgram(max(cp(x)), cp(x).max());
	}

	/** {@code x.sum()} is {@code sum(x)}. */
	@Test(timeout = 60000)
	public void instanceSumIsSum() {
		PackedCollection x = values();
		assertSameProgram(sum(cp(x)), cp(x).sum());
	}

	/** {@code mean(x)} is {@code sum(x).divide(n)}. */
	@Test(timeout = 60000)
	public void meanIsSumOverCount() {
		PackedCollection x = values();
		assertSameProgram(mean(cp(x)), sum(cp(x)).divide(x.getShape().getSize()));
	}

	/** {@code subtractMean(x)} is {@code x.subtract(mean(x))}. */
	@Test(timeout = 60000)
	public void subtractMeanIsDifferenceFromMean() {
		PackedCollection x = values();
		assertSameProgram(subtractMean(cp(x)), cp(x).subtract(mean(cp(x))));
	}

	/** {@code variance(x)} is {@code mean(sq(subtractMean(x)))}. */
	@Test(timeout = 60000)
	public void varianceIsMeanSquaredDeviation() {
		PackedCollection x = values();
		assertSameProgram(variance(cp(x)), mean(sq(subtractMean(cp(x)))));
	}

	/** {@code sqrt(x)} is {@code pow(x, 0.5)}. */
	@Test(timeout = 60000)
	public void sqrtIsHalfPower() {
		PackedCollection x = positiveValues();
		assertSameProgram(sqrt(cp(x)), pow(cp(x), c(0.5)));
	}

	/** {@code x.multiply(-1)} is {@code x.minus()}. */
	@Test(timeout = 60000)
	public void multiplyByMinusOneIsMinus() {
		PackedCollection x = values();
		assertSameProgram(cp(x).minus(), cp(x).multiply(-1.0));
	}

	/** {@code x.sq()} is {@code sq(x)}. */
	@Test(timeout = 60000)
	public void instanceSqIsSq() {
		PackedCollection x = values();
		assertSameProgram(sq(cp(x)), cp(x).sq());
	}

	/**
	 * Finding: the square of {@code x} is a product through {@code sq(x)} and a power through
	 * {@code pow(x, 2)} (and {@code x.pow(2)}).
	 */
	@Test(timeout = 60000)
	public void squareIsTwoPrograms() {
		PackedCollection x = values();
		assertRejectedAsSameProgram("sq vs pow(2)", sq(cp(x)), pow(cp(x), c(2.0)));
	}

	/**
	 * Finding: the reciprocal of {@code x} is a power through {@code x.reciprocal()} and a
	 * quotient through {@code divide(c(1), x)}.
	 */
	@Test(timeout = 60000)
	public void reciprocalIsTwoPrograms() {
		PackedCollection x = positiveValues();
		assertRejectedAsSameProgram("reciprocal vs 1 / x", cp(x).reciprocal(), divide(c(1.0), cp(x)));
	}

	/**
	 * Finding: the softmax of each row is a quotient of exponentials through
	 * {@code DistributionFeatures.softmax} and the exponential of the log-softmax (with the row
	 * maximum held constant for differentiation) through the {@code ActivationFeatures} softmax
	 * layers, so the two differ in program and in gradient graph.
	 */
	@Test(timeout = 60000)
	public void softmaxIsTwoPrograms() {
		PackedCollection x = new PackedCollection(shape(4, 8)).randnFill();
		assertRejectedAsSameProgram("softmax vs exp(logSoftmax)",
				softmax(cp(x).traverse(1)), logSoftmax(cp(x)).exp());
	}

	/**
	 * Finding: the maximum of a vector is a {@code CollectionMaxComputation} through
	 * {@code max(x)} and a row gather at {@code indexOfMax(x)} through
	 * {@code rows(..., x, indexOfMax(x))}, which is how the top-k routing stage reads the largest
	 * score it has already ranked, while computing {@code max(scores)} again beside it.
	 */
	@Test(timeout = 60000)
	public void maximumIsTwoPrograms() {
		PackedCollection x = values();
		int size = x.getShape().getSize();
		CollectionProducer gathered = rows(shape(1, 1), reshape(shape(size, 1), cp(x)), indexOfMax(cp(x)))
				.reshape(shape(1));
		assertRejectedAsSameProgram("max vs gather at indexOfMax", max(cp(x)), gathered);
	}

	/**
	 * Finding: for a collection that is not a flat vector, {@code indicesOfMax(x, 1)} searches a
	 * reshaped view of it while {@code indexOfMax(x)}, whose traversal covers the whole
	 * collection, searches it directly; the request is the same but the programs are not.
	 */
	@Test(timeout = 60000)
	public void singlePositionOfAShapedCollectionIsTwoPrograms() {
		PackedCollection x = new PackedCollection(shape(2, 3)).randnFill();
		assertRejectedAsSameProgram("indicesOfMax(x, 1) vs indexOfMax(x) for shape (2, 3)",
				indexOfMax(cp(x).traverse(0)), indicesOfMax(cp(x).traverse(0), 1));
	}

	/**
	 * Asserts that {@link #assertSameProgram} rejects a pair of producers, which is the evidence
	 * that the two paths build different programs for the same request.
	 *
	 * @param finding  the pair, for the log and the failure message
	 * @param expected the producer of one path
	 * @param actual   the producer of the other path
	 */
	private void assertRejectedAsSameProgram(String finding, CollectionProducer expected, CollectionProducer actual) {
		log("finding=" + finding + " evidence=" + assertDifferentProgram(expected, actual));
	}

	/** Returns a random vector of eight values. */
	private PackedCollection values() {
		return new PackedCollection(shape(8)).randnFill();
	}

	/** Returns a vector of eight positive values. */
	private PackedCollection positiveValues() {
		return cp(values()).abs().add(1.0).evaluate();
	}
}
