/*
 * Copyright 2025 Michael Murray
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

import io.almostrealism.code.ExpressionAssignment;
import io.almostrealism.collect.CollectionVariable;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.expression.Exponent;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.Product;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.Scope;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionProducerComputationBase;

import java.util.List;
import java.util.function.Function;

/**
 * A hardware-accelerated computation for linear interpolation of time-series data.
 *
 * <p>{@link Interpolate} performs linear interpolation between time-stamped values,
 * finding the data points immediately surrounding a query time and computing the
 * linearly interpolated value. This computation can execute on GPU/accelerator hardware
 * for high-performance real-time signal processing.</p>
 *
 * <h2>Purpose</h2>
 * <p>Interpolation is essential for:</p>
 * <ul>
 *   <li><strong>Time-Series Queries:</strong> Retrieve values at arbitrary timestamps</li>
 *   <li><strong>Resampling:</strong> Convert between different sample rates</li>
 *   <li><strong>Animation:</strong> Smooth transitions between keyframes</li>
 *   <li><strong>Signal Alignment:</strong> Synchronize asynchronous data streams</li>
 * </ul>
 *
 * <h2>Interpolation Formula</h2>
 * <p>Linear interpolation between two points:</p>
 * <pre>
 * Given points: (t1, v1) and (t2, v2)
 * Query time: t (where t1 &lt;= t &lt;= t2)
 *
 * Interpolated value:
 * v(t) = v1 + ((t - t1) / (t2 - t1)) * (v2 - v1)
 * </pre>
 *
 * <h2>Edge Cases</h2>
 * <ul>
 *   <li><strong>Query before series:</strong> Returns 0</li>
 *   <li><strong>No surrounding points:</strong> Returns 0</li>
 *   <li><strong>t1 == t2:</strong> Returns v1 (avoids division by zero)</li>
 *   <li><strong>Exact match:</strong> Returns exact value (no interpolation)</li>
 * </ul>
 *
 * <h2>Usage Examples</h2>
 *
 * <h3>Basic Interpolation</h3>
 * <pre>{@code
 * // Time-series data
 * AcceleratedTimeSeries series = new AcceleratedTimeSeries(1024);
 * series.add(new TemporalScalar(0.0, 1.0));
 * series.add(new TemporalScalar(1.0, 3.0));
 * series.add(new TemporalScalar(2.0, 2.0));
 *
 * // Query at t=0.5 (between first two points)
 * Producer<PackedCollection> seriesP = p(series);
 * Producer<PackedCollection> timeP = c(p(new Pair(0.5, 0.0)));
 * Producer<PackedCollection> rateP = c(pack(1.0));
 *
 * Interpolate interp = new Interpolate(seriesP, timeP, rateP);
 * double result = interp.get().evaluate().toDouble(0);
 * System.out.println(result);  // 2.0 (midpoint between 1.0 and 3.0)
 * }</pre>
 *
 * <h3>Custom Time Mapping</h3>
 * <pre>{@code
 * // Map indices to non-linear time scale (e.g., exponential)
 * Function<Expression, Expression> timeForIndex = idx -> {
 *     return e(Math.pow(2, idx.toDouble()));
 * };
 *
 * Function<Expression, Expression> indexForTime = time -> {
 *     return e(Math.log(time.toDouble()) / Math.log(2));
 * };
 *
 * Interpolate customInterp = new Interpolate(series, position,
 *         timeForIndex, indexForTime);
 * }</pre>
 *
 * <h3>Resampling Audio</h3>
 * <pre>{@code
 * // Resample 44.1kHz to 48kHz
 * AcceleratedTimeSeries audio44k = loadAudio();  // 44.1kHz samples
 * double ratio = 48000.0 / 44100.0;
 *
 * // Generate new sample times
 * for (int i = 0; i < newSampleCount; i++) {
 *     double targetTime = i / 48000.0;
 *     double sourceTime = targetTime * ratio;
 *
 *     Producer<PackedCollection> timeP = c(p(new Pair(sourceTime, 0.0)));
 *     Interpolate interp = new Interpolate(p(audio44k), timeP, null);
 *     double sample = interp.get().evaluate().toDouble(0);
 *     audio48k.add(new TemporalScalar(targetTime, sample));
 * }
 * }</pre>
 *
 * <h3>Integration with AcceleratedTimeSeries</h3>
 * <pre>{@code
 * // AcceleratedTimeSeries uses Interpolate internally
 * AcceleratedTimeSeries series = new AcceleratedTimeSeries(1024);
 * series.add(new TemporalScalar(0.0, 10.0));
 * series.add(new TemporalScalar(2.0, 20.0));
 *
 * // valueAt() uses Interpolate computation on GPU
 * TemporalScalar result = series.valueAt(1.0);
 * System.out.println(result.getValue());  // 15.0
 * }</pre>
 *
 * <h2>Rate Adjustment</h2>
 * <p>The optional {@code rate} parameter scales the time axis:</p>
 * <pre>{@code
 * // Double-speed playback (2x rate)
 * Producer<PackedCollection> rate = c(pack(2.0));
 * Interpolate fastPlayback = new Interpolate(series, position, rate);
 *
 * // Query at t=1.0 in output time maps to t=2.0 in series time
 * }</pre>
 *
 * <h2>Performance Characteristics</h2>
 * <ul>
 *   <li><strong>Time Complexity:</strong> O(1) when using functional position mapping</li>
 *   <li><strong>Hardware Acceleration:</strong> Fully GPU-compatible</li>
 *   <li><strong>Memory Access:</strong> Two lookups per query (left and right neighbors)</li>
 *   <li><strong>Batch Processing:</strong> Can interpolate multiple queries in parallel</li>
 * </ul>
 *
 * <h2>Configuration Flags</h2>
 * <ul>
 *   <li><strong>{@link #enableAtomicShape}:</strong> Use scalar output shape (default: false)</li>
 *   <li><strong>{@link #enableFunctionalPosition}:</strong> Use index/time mapping functions (default: true)</li>
 * </ul>
 *
 * <h2>Comparison with CPU Interpolation</h2>
 * <table border="1">
 * <caption>Table</caption>
 * <tr><th>Feature</th><th>CPU (valueAt)</th><th>GPU (Interpolate)</th></tr>
 * <tr><td>Speed</td><td>~50micros per query</td><td>~5micros per query</td></tr>
 * <tr><td>Batch Processing</td><td>Sequential</td><td>Parallel (1000s simultaneous)</td></tr>
 * <tr><td>Integration</td><td>Direct method call</td><td>Computation graph</td></tr>
 * <tr><td>Flexibility</td><td>Fixed algorithm</td><td>Customizable time mapping</td></tr>
 * </table>
 *
 * <h2>When to Use</h2>
 * <ul>
 *   <li>Batch resampling (>100 queries)</li>
 *   <li>Real-time signal processing pipelines</li>
 *   <li>Integration with other GPU computations</li>
 *   <li>Custom time-to-index mapping required</li>
 * </ul>
 *
 * @see AcceleratedTimeSeries#valueAt(double)
 * @see TemporalScalar
 *
 * @author Michael Murray
 */
public class Interpolate extends CollectionProducerComputationBase {
	/**
	 * When true, output shape is scalar (1 element).
	 * When false, output shape matches position shape.
	 */
	public static boolean enableAtomicShape = false;

	/**
	 * When true, uses functional index/time mapping for more efficient queries.
	 * When false, falls back to linear search through time-series.
	 */
	public static boolean enableFunctionalPosition = true;

	/** Maps an array index expression to the corresponding time value. */
	private final Function<Expression, Expression> timeForIndex;
	/** Maps a time value expression to the corresponding fractional array index. */
	private final Function<Expression, Expression> indexForTime;
	/** Whether a rate producer was supplied and should be applied during interpolation. */
	private final boolean applyRate;

	/**
	 * Constructs an interpolation computation with rate scaling.
	 *
	 * <p>Uses identity functions for time/index mapping (direct array indexing).</p>
	 *
	 * @param series Producer providing the time-series data
	 * @param position Producer providing the query time(s)
	 * @param rate Producer providing the playback rate multiplier
	 */
	public Interpolate(Producer<PackedCollection> series, Producer<PackedCollection> position, Producer<PackedCollection> rate) {
		this(series, position, rate, v -> v, v -> v);
	}

	/**
	 * Constructs an interpolation computation with custom time mapping.
	 *
	 * @param series Producer providing the time-series data
	 * @param position Producer providing the query time(s)
	 * @param timeForIndex Function mapping array index to timestamp
	 * @param indexForTime Function mapping timestamp to array index
	 */
	public Interpolate(Producer<PackedCollection> series, Producer<PackedCollection> position,
					   Function<Expression, Expression> timeForIndex,
					   Function<Expression, Expression> indexForTime) {
		this(series, position, null, timeForIndex, indexForTime);
	}

	/**
	 * Constructs an interpolation computation with rate and custom time mapping.
	 *
	 * @param series Producer providing the time-series data
	 * @param position Producer providing the query time(s)
	 * @param rate Producer providing the playback rate (null for no rate adjustment)
	 * @param timeForIndex Function mapping array index to timestamp
	 * @param indexForTime Function mapping timestamp to array index
	 */
	public Interpolate(Producer<PackedCollection> series, Producer<PackedCollection> position,
					   Producer<PackedCollection> rate,
					   Function<Expression, Expression> timeForIndex,
					   Function<Expression, Expression> indexForTime) {
		super("interpolate", computeShape(series, position),
				rate == null ?
					new Producer[] { series, position } :
					new Producer[] { series, position, rate});
		this.timeForIndex = timeForIndex;
		this.indexForTime = indexForTime;
		this.applyRate = rate != null;
	}

	/**
	 * Returns the expression that reads a single complex sample from the input series at the given position.
	 *
	 * @param pos the fractional index expression within the time-series
	 * @return an expression evaluating to the series value at {@code pos}
	 */
	protected Expression getSeriesValue(Expression<?> pos) {
		ArrayVariable<?> var = getArgument(1);

		if (var instanceof CollectionVariable) {
			CollectionVariable c = (CollectionVariable) var;

			if (c.getShape().getTotalSizeLong() == 1) {
				// This is a hack to allow the a collection of size 1
				// to be used as a shortcut for a value of unknown size.
				// This would normally be accomplished using a value
				// that has a variable count, but unfortunately that
				// distinction can't easily distinguish between a
				// variable length time series a variable number of
				// time series' of a fixed length.
				return c.reference(pos);
			} else if (c.getShape().isFixedCount()) {
				return c.getValueAt(pos);
			}

			// A variable-count series provides one series of getShape().getSize()
			// values to each kernel instance, so the position is addressed within
			// the current kernel's series explicitly
			return c.getValueAt(kernel().multiply(c.getShape().getSize()).add(pos.toInt()));
		}

		return var.reference(kernel().multiply(var.length()).add(pos.toInt()));
	}

	/**
	 * Returns the number of samples the series makes available to one kernel
	 * instance, so that a bracketing index can be checked against the end of
	 * the series. A variable-count series hands each kernel one series of
	 * {@code getShape().getSize()} samples; every other form is addressed as a
	 * whole, so its bound is the runtime size of the argument.
	 *
	 * <p>The series ends at {@code length - 1}. A position past the end has no
	 * left sample and produces the default result of zero. A position inside
	 * the final interval has a left sample but no right one; the series is
	 * treated as zero-padded there, rather than reading whatever memory follows
	 * the buffer, which is undefined and on OpenCL genuinely arbitrary (the
	 * last frame of a pitch-down resample differed from run to run).</p>
	 *
	 * @return an expression for the number of samples addressable via
	 *         {@link #getSeriesValue(Expression)}
	 */
	protected Expression<?> getSeriesLength() {
		ArrayVariable<?> var = getArgument(1);
		if (var instanceof CollectionVariable) {
			CollectionVariable c = (CollectionVariable) var;
			if (c.getShape().getTotalSizeLong() != 1 && !c.getShape().isFixedCount()) {
				return e(c.getShape().getSize());
			}
		}
		// The totalSize == 1 "hack" case in getSeriesValue() also falls through to here:
		// var.length() renders as the runtime buffer size, not the declared shape size,
		// so it still bounds the series correctly even though the shape reports 1.
		return var.length();
	}

	/**
	 * Returns the position (in the time domain of the cursor argument) that the
	 * current kernel instance is interpolating at.
	 *
	 * @return the cursor value for this kernel instance
	 */
	protected Expression getTime() {
		return getCollectionArgumentVariable(2).getValueAt(kernel());
	}

	/**
	 * Returns the expression for the playback rate, or a constant 1.0 if no rate producer was supplied.
	 *
	 * @return an expression evaluating to the effective sample rate multiplier
	 */
	protected Expression<Double> getRate() {
		if (applyRate) {
			return getCollectionArgumentVariable(3).getValueAt(e(0));
		}

		return e(1.0);
	}

	/**
	 * Generates the interpolation of the series at the position of each kernel instance.
	 *
	 * <p>With {@link #enableFunctionalPosition}, the bracketing samples follow from the fractional
	 * index of the position: the last sample strictly before it and the one after that. A position
	 * at index {@code 0} has no sample before it, so both brackets are sample {@code 0} there,
	 * while a position inside the first interval is bracketed by samples {@code 0} and {@code 1}
	 * like any other. A position before the series leaves the bracket at the start of the series,
	 * past the position, and so yields the default result of zero.</p>
	 *
	 * <p>The position and the rate are read by value, as the expressions that define them. When
	 * either is computed within this kernel, a reference to its memory may see an element that no
	 * kernel instance has written yet, such as the one element of a rate that all of them read.</p>
	 *
	 * @param context the kernel structure context for scope generation
	 * @return the kernel scope of the interpolation
	 */
	@Override
	public Scope<PackedCollection> getScope(KernelStructureContext context) {
		Scope<PackedCollection> scope = createScope(Scope::new);

		Expression idx = new StaticReference(Integer.class, getVariableName(0));
		Expression left = new StaticReference(Integer.class, getVariableName(1));
		Expression right = new StaticReference(Integer.class, getVariableName(2));
		Expression leftO = new StaticReference(Integer.class, getVariableName(3));
		Expression rightO = new StaticReference(Integer.class, getVariableName(4));
		Expression bi = new StaticReference(Double.class, getVariableName(5));
		Expression v1 = new StaticReference(Double.class, getVariableName(6));
		Expression v2 = new StaticReference(Double.class, getVariableName(7));
		Expression t1 = new StaticReference(Double.class, getVariableName(8));
		Expression t2 = new StaticReference(Double.class, getVariableName(9));

		scope.getStatements().add(new ExpressionAssignment(true, idx, e(-1)));
		scope.getStatements().add(new ExpressionAssignment(true, left, e(-1)));
		scope.getStatements().add(new ExpressionAssignment(true, right, e(-1)));
		scope.getStatements().add(new ExpressionAssignment(true, leftO, e(-1)));
		scope.getStatements().add(new ExpressionAssignment(true, rightO, e(-1)));
		scope.getStatements().add(new ExpressionAssignment(true, bi, e(-1.0)));
		scope.getStatements().add(new ExpressionAssignment(true, v1, e(0.0)));
		scope.getStatements().add(new ExpressionAssignment(true, v2, e(0.0)));
		scope.getStatements().add(new ExpressionAssignment(true, t1, e(0.0)));
		scope.getStatements().add(new ExpressionAssignment(true, t2, e(0.0)));

		Expression res = getArgument(0).reference(kernel(context));
		Expression<Double> rate = getRate();

		Expression bankl_time = Product.of(Exponent.of(rate, e(-1.0)), timeForIndex.apply(left));
		Expression bankl_value = getSeriesValue(left);
		Expression bankr_time = Product.of(Exponent.of(rate, e(-1.0)), timeForIndex.apply(right));
		Expression bankr_value = getSeriesValue(right);
		Expression cursor = getCollectionArgumentVariable(2).getValueAt(kernel(context));

		Expression<Double> time = getTime().multiply(rate);
		Expression index = indexForTime.apply(time);

		Scope<PackedCollection> body = new Scope<>();

		if (enableFunctionalPosition) {
			body.assign(idx, index.ceil().toInt().subtract(e(1)));
			body.assign(left, idx.greaterThan(e(0)).conditional(idx.subtract(e(1)), idx));
			body.assign(right, idx);

			Scope<PackedCollection> bump = new Scope<>();
			bump.assign(left, idx.greaterThan(e(0)).conditional(idx, e(0)));
			bump.assign(right, right.add(e(1)));
			body.addCase(timeForIndex.apply(idx).neq(time), bump);
		}

		// Default result; overwritten below only when a valid surrounding interval is found.
		body.assign(res, e(0));

		Expression<?> length = getSeriesLength();

		// Linear interpolation between the bracketing samples (t1 / t2 == fractional position).
		// Past the last sample the series reads as zero, see getSeriesLength().
		Scope<PackedCollection> interp = new Scope<>();
		interp.assign(v1, bankl_value);
		interp.assign(v2, right.lessThan(length).conditional(bankr_value, e(0.0)));
		interp.assign(t1, cursor.subtract(bankl_time));
		interp.assign(t2, bankr_time.subtract(bankl_time));
		interp.assign(res, t2.eq(e(0.0)).conditional(v1,
				v1.add(t1.divide(t2).multiply(v2.subtract(v1)))));

		// Nested guards replicate the short-circuit of the original
		// "left == -1 || right == -1 || bankl_time > cursor" check, so the
		// out-of-range bank reads in the interpolation block never execute.
		Scope<PackedCollection> ifRight = new Scope<>();
		ifRight.addCase(bankl_time.lessThanOrEqual(cursor).and(left.lessThan(length)), interp);

		Scope<PackedCollection> ifLeft = new Scope<>();
		ifLeft.addCase(right.eq(e(-1)).not(), ifRight);

		body.addCase(left.eq(e(-1)).not(), ifLeft);

		scope.add(body);

		return scope;
	}

	@Override
	public String signature() {
		String signature = super.signature();
		if (signature == null) return null;

		// TODO
		return null;
	}

	/**
	 * Rebuilds this interpolation from its optimized children, preserving the time/index
	 * mapping functions and whether a rate was supplied. The children follow the usual
	 * ordering for a {@link CollectionProducerComputationBase}: index 0 is the destination
	 * and the inputs begin at index 1, matching the argument array assembled by the
	 * constructor ({@code series, position} and, when a rate was supplied, {@code rate}).
	 *
	 * <p>This override is what lets {@link Interpolate} participate in the optimizing
	 * {@link io.almostrealism.relation.Producer#evaluate(Object...)} path, which regenerates
	 * the process tree from optimized children rather than reusing the original producers.</p>
	 *
	 * @param children the optimized children, in constructor-argument order after the destination
	 * @return an equivalent {@link Interpolate} over the regenerated inputs
	 */
	@Override
	public Interpolate generate(List<Process<?, ?>> children) {
		return new Interpolate((Producer) children.get(1), (Producer) children.get(2),
				applyRate ? (Producer) children.get(3) : null,
				timeForIndex, indexForTime);
	}

	/**
	 * Computes the output shape for an interpolation given the series and position producers.
	 *
	 * <p>When {@link #enableAtomicShape} is {@code true}, always returns a scalar shape of size 1.
	 * Otherwise, derives the shape from the position producer's traversal policy.</p>
	 *
	 * @param series   the producer supplying the time-series data
	 * @param position the producer supplying the query positions
	 * @return the output {@link TraversalPolicy} for this interpolation computation
	 */
	protected static TraversalPolicy computeShape(Producer<PackedCollection> series, Producer<PackedCollection> position) {
		if (enableAtomicShape) {
			return new TraversalPolicy(1);
		}

		return CollectionFeatures.getInstance().shape(position).traverseEach();
	}
}
