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

package org.almostrealism.time.computations;

import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.expression.Absolute;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.LongConstant;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.TraversableRepeatedProducerComputation;

import java.util.List;

/**
 * Reads a signal at evenly spaced positions, a whole number of input samples apart or not, with a
 * Blackman-windowed sinc interpolator. {@link Interpolate} reads between two neighbouring samples and
 * {@link MultiOrderFilter} weighs the samples around an input position with fixed coefficients; here
 * the weights depend on where each output sample falls between input samples.
 *
 * <p>Output sample {@code i} is the signal at position {@code t = i * inputStep / outputStep}:
 * {@code sum x[m] * cutoff * sinc(cutoff * (t - m)) * blackman(t - m)} over the {@code taps} samples
 * {@code m} nearest to {@code t}, where {@code sinc(u) = sin(pi u) / (pi u)}. Samples outside the
 * signal are zero.</p>
 *
 * <p>Each output sample is one kernel thread that loops over the taps, so the memory needed is that
 * of the signal and the result, and the number of taps does not limit the length of either.</p>
 *
 * <p>The position is integer arithmetic on the output index: its whole part is the 64-bit quotient
 * {@code i * inputStep / outputStep} and its fraction the remainder over {@code outputStep}. Both are
 * exact for a signal of any length on a single-precision backend, where a position held as a value
 * is rounded beyond {@code 2^24} samples.</p>
 *
 * @see org.almostrealism.time.TemporalFeatures#bandLimitedResample
 *
 * @author Michael Murray
 */
public class SincResampleComputation extends TraversableRepeatedProducerComputation {
	/** The numerator of the distance, in input samples, between output samples. */
	private final int inputStep;

	/** The denominator of the distance, in input samples, between output samples. */
	private final int outputStep;

	/** The end of the pass band, as a fraction of the Nyquist frequency of the signal. */
	private final double cutoff;

	/** The number of samples of the signal. */
	private final int length;

	/** The window applied to the sinc. */
	private final WindowComputation window;

	/**
	 * Creates a resampling of a signal.
	 *
	 * @param shape      the shape of the result, one output sample per kernel thread
	 * @param inputStep  the numerator of the distance, in input samples, between output samples
	 * @param outputStep the denominator of that distance
	 * @param cutoff     the end of the pass band, as a fraction of the Nyquist frequency of the signal
	 * @param taps       the number of input samples each output sample is formed from; even
	 * @param signal     the signal, a flat collection
	 */
	public SincResampleComputation(TraversalPolicy shape, int inputStep, int outputStep, double cutoff,
								   int taps, Producer<PackedCollection> signal) {
		super("sincResample", shape, taps, signal);
		if (inputStep <= 0 || outputStep <= 0 || taps <= 0 || taps % 2 != 0) {
			throw new IllegalArgumentException("Invalid resampling: step " + inputStep + "/" + outputStep +
					", " + taps + " taps");
		}

		this.inputStep = inputStep;
		this.outputStep = outputStep;
		this.cutoff = cutoff;
		this.length = shape(signal).getTotalSize();
		this.window = WindowComputation.blackman(taps + 1);

		// The base constructor captures the signature before the fields it includes are assigned
		init();
	}

	/**
	 * Returns zero: every output sample starts its sum empty.
	 *
	 * @param args  the traversable arguments
	 * @param index the position within the output block
	 * @return an {@link Expression} for 0.0
	 */
	@Override
	protected Expression<?> getInitialValue(TraversableExpression[] args, Expression index) {
		return e(0.0);
	}

	/**
	 * Returns the sum of one output sample after one more tap.
	 *
	 * @param args        the traversable arguments, the output followed by the signal
	 * @param globalIndex the global index
	 * @param localIndex  the tap
	 * @return the updated sum
	 */
	@Override
	protected Expression<?> getExpression(TraversableExpression[] args, Expression globalIndex, Expression localIndex) {
		return getCurrentOutputValue(getOutputVariable(), globalIndex)
				.add(contribution(args[1], kernelIndex(globalIndex), localIndex));
	}

	/**
	 * Returns one output sample with the sum over the taps written out, for a consumer that embeds
	 * this computation.
	 *
	 * @param index the output sample
	 * @return its value
	 */
	@Override
	public Expression<Double> getValueAt(Expression index) {
		TraversableExpression[] args = getTraversableArguments(index);
		Expression value = e(0.0);

		for (int tap = 0; tap < count; tap++) {
			value = value.add(contribution(args[1], index, e(tap)));
			value = value.generate(value.flatten());
		}

		return value;
	}

	/**
	 * Returns what one input sample contributes to one output sample.
	 *
	 * @param signal the signal
	 * @param target the output sample
	 * @param tap    which of the input samples nearest to the position of {@code target}
	 * @return the weighted input sample, or zero when it lies outside the signal
	 */
	private Expression<?> contribution(TraversableExpression signal, Expression<?> target,
									   Expression<? extends Number> tap) {
		int half = count / 2;
		Expression<? extends Number> reached = target.toLong(true).multiply(new LongConstant((long) inputStep));
		Expression<?> sample = reached.divide(outputStep).toInt(true).add(tap).subtract(half - 1);
		Expression<?> distance = reached.imod(outputStep).toDouble().divide((double) outputStep)
				.add(e(half - 1.0)).subtract(tap);

		Expression<?> angle = distance.multiply(e(Math.PI));
		Expression<?> centre = Absolute.of(distance).lessThan(e(1e-9));
		Expression<?> sinc = centre.conditional(e(cutoff), angle.multiply(e(cutoff)).sin()
				.divide(centre.conditional(e(1.0), angle)));
		Expression<?> valid = sample.greaterThanOrEqual(0).and(sample.lessThan(length));
		return valid.conditional(signal.getValueAt(valid.conditional(sample, e(0)))
				.multiply(sinc).multiply(window.valueAt(distance.add(e((double) half)))), e(0.0));
	}

	/**
	 * Extends the signature with the values the generated loop depends on.
	 *
	 * @return the signature, or null if the parent signature is null
	 */
	@Override
	public String signature() {
		String signature = super.signature();
		if (signature == null) return null;
		return signature + "{step=" + inputStep + "/" + outputStep + ",cutoff=" + cutoff +
				",taps=" + count + ",length=" + length + "}";
	}

	/**
	 * Creates the same resampling of another input.
	 *
	 * @param children the output destination followed by the signal
	 * @return the resampling of that signal
	 */
	@Override
	public SincResampleComputation generate(List<Process<?, ?>> children) {
		return new SincResampleComputation(getShape(), inputStep, outputStep, cutoff, count,
				(Producer<PackedCollection>) children.get(1));
	}
}
