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

import io.almostrealism.profile.OperationSource;
import io.almostrealism.uml.Signature;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.stats.DistributionFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Evidence for the audit of collection API requests that can be expressed by more than one
 * method, recorded in {@code docs/internals/collection-request-audit.md}.
 *
 * <p>Each pair of methods that asks for the same thing is compiled.
 * The pairs that build one computation are asserted to with {@link #assertSameProgram}.
 * The pairs that build different programs are the audit's findings: the programs of each are
 * compared by {@link #assertDifferentProgram}, which records that the inconsistency exists. The
 * pairs that are different computations but compile to the same source are findings too, and are
 * asserted as such. When a finding is fixed by making one method dispatch to the other, its test here is changed to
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
	 * {@code indicesOfMax(x, 1)} is {@code indexOfMax(x)} for a collection of any shape that is
	 * traversed as one group, not only for a flat vector.
	 */
	@Test(timeout = 60000)
	public void singlePositionOfAShapedCollectionIsIndexOfMax() {
		PackedCollection x = new PackedCollection(shape(2, 3)).randnFill();
		assertSameProgram(indexOfMax(cp(x).traverse(0)), indicesOfMax(cp(x).traverse(0), 1));
	}

	/**
	 * An extremum with zero is one program however it is asked for: {@code rectify(x)},
	 * {@code max(c(0), x)}, {@code max(x, zeros)} and {@code max(zeros, x)} compile to the program
	 * of {@code max(x, c(0))}, and {@code min(c(0), x)}, {@code min(x, zeros)} and
	 * {@code min(zeros, x)} to that of {@code min(x, c(0))}.
	 */
	@Test(timeout = 60000)
	public void extremumWithZeroIsOneProgram() {
		PackedCollection x = values();
		CollectionProducer zeros = zeros(x.getShape());
		assertSameProgram(max(cp(x), c(0.0)), rectify(cp(x)));
		assertSameProgram(max(cp(x), c(0.0)), max(c(0.0), cp(x)));
		assertSameProgram(max(cp(x), c(0.0)), max(cp(x), zeros));
		assertSameProgram(max(cp(x), c(0.0)), max(zeros, cp(x)));
		assertSameProgram(min(cp(x), c(0.0)), min(c(0.0), cp(x)));
		assertSameProgram(min(cp(x), c(0.0)), min(cp(x), zeros));
		assertSameProgram(min(cp(x), c(0.0)), min(zeros, cp(x)));
	}

	/**
	 * An extremum with any other constant is one program too: {@code max(c(v), x)} compiles to the
	 * program of {@code max(x, c(v))}, and {@code min(c(v), x)} to that of {@code min(x, c(v))}.
	 */
	@Test(timeout = 60000)
	public void extremumWithConstantIsOneProgram() {
		PackedCollection x = values();
		assertSameProgram(max(cp(x), c(0.25)), max(c(0.25), cp(x)));
		assertSameProgram(max(cp(x), c(0.25)), max(constant(x.getShape(), 0.25), cp(x)));
		assertSameProgram(min(cp(x), c(0.25)), min(c(0.25), cp(x)));
	}

	/**
	 * Finding: the square of {@code x} is a product through {@code sq(x)} and a power through
	 * {@code pow(x, 2)} (and {@code x.pow(2)}). The two are simplified to the same kernel source,
	 * but they are different computations.
	 */
	@Test(timeout = 60000)
	public void squareIsTwoComputations() {
		PackedCollection x = values();
		assertSeparateComputations(sq(cp(x)), pow(cp(x), c(2.0)));
	}

	/**
	 * Finding: the reciprocal of {@code x} is a power through {@code x.reciprocal()} and a
	 * quotient through {@code divide(c(1), x)}. The two are simplified to the same kernel source,
	 * but they are different computations.
	 */
	@Test(timeout = 60000)
	public void reciprocalIsTwoComputations() {
		PackedCollection x = positiveValues();
		assertSeparateComputations(cp(x).reciprocal(), divide(c(1.0), cp(x)));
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
		assertFinding("softmax vs exp(logSoftmax)",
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
		assertFinding("max vs gather at indexOfMax", max(cp(x)), gathered);
	}

	/**
	 * Asserts that a pair of producers compile to different programs, which is the evidence that
	 * the two paths build different programs for the same request, and logs the first difference.
	 *
	 * @param finding  the pair, for the log and the failure message
	 * @param expected the producer of one path
	 * @param actual   the producer of the other path
	 */
	private void assertFinding(String finding, CollectionProducer expected, CollectionProducer actual) {
		log("finding=" + finding + " evidence=" + assertDifferentProgram(expected, actual));
	}

	/**
	 * Asserts that a pair of producers are different computations although they compile to the same
	 * kernel source: their classes and signatures differ, so each has a derivative of its own, and
	 * the kernel is compiled and cached once for each.
	 *
	 * @param expected the producer of one path
	 * @param actual   the producer of the other path
	 */
	private void assertSeparateComputations(CollectionProducer expected, CollectionProducer actual) {
		Assert.assertNotEquals(expected.getClass(), actual.getClass());
		Assert.assertNotNull(Signature.of(expected));
		Assert.assertNotNull(Signature.of(actual));
		Assert.assertNotEquals(Signature.of(expected), Signature.of(actual));

		List<OperationSource> programs = compiledPrograms(expected);
		List<OperationSource> others = compiledPrograms(actual);
		Assert.assertEquals(1, programs.size());
		Assert.assertEquals(1, others.size());
		Assert.assertEquals(programs.get(0).canonicalForm(), others.get(0).canonicalForm());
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
