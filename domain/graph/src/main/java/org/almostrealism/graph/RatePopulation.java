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

package org.almostrealism.graph;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.time.DifferentiableTemporal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * A population of firing-rate units coupled through a dense, signed weight matrix, whose time
 * step is expressed entirely as {@link CollectionProducer} math over device-resident state.
 *
 * <p>The rates {@code r} follow</p>
 * <pre>
 *   tau (.) dr/dt = -r + f(g (.) s (.) (W r) + b + input)
 * </pre>
 * <p>where {@code W} is the {@code [n, n]} coupling matrix (row = target unit, column = source
 * unit, so the input to unit {@code i} is row {@code i} of {@code W} times the rates), {@code s}
 * an optional per-row scale of {@code n} values, {@code (.)} the element-wise product, {@code g}
 * the gain (one value for every unit, or one per unit), {@code b} a per-unit bias, {@code tau}
 * the time constant (one value, or one per unit) and {@code input} an external drive the caller
 * (or a boundary input of the simulation loop owner) writes. Applying the row scale after the
 * product is the same as {@code diag(s) W r}, costs {@code n} multiplications per step, and never
 * copies {@code W}.</p>
 *
 * <h2>Parameters</h2>
 * <p>The gain, bias and time constant are collections read from device memory, so a trainer can
 * update them in place and the scalar and per-unit populations are one program. A one-value gain
 * or time constant is repeated to {@code n} values in the graph ({@code repeat}), so the gradient
 * with respect to it is the sum over units and has the collection's shape {@code (1)}. The decay
 * {@code d = exp(-dt / tau)} is formed in the graph, so its gradient with respect to {@code tau}
 * follows from the written formula.</p>
 *
 * <p>{@link #getParameters()} returns, in this order, {@code "weights"}, {@code "gain"} and
 * {@code "bias"}. The time constant is deliberately not a parameter: a trainer may apply any
 * update to a parameter, and nothing obliges an update to keep {@code tau} positive. Every element
 * of the time constant must stay positive while a compiled step reads it; {@code tau < 0} gives
 * {@code d > 1}, which breaks the bound on the rates, and {@code tau = 0} makes the decay's
 * gradient not finite. This is a documented precondition on a borrowed collection, not a checked
 * one. The row scale is not a parameter either.</p>
 *
 * <p>A trainable time constant is log-parameterized: a population built by
 * {@link #withLogTimeConstant} holds {@code rho = log(tau)}, forms {@code tau = exp(rho)} in the
 * graph, and adds {@code "logTimeConstant"} as a fourth parameter. {@code tau} is then positive for
 * every finite {@code rho}, so no update can break the precondition above.</p>
 *
 * <h2>Activation</h2>
 * <p>The default activation is a saturating rectifier,
 * {@code f(x) = rMax * tanh(max(x, 0) / rMax)}, whose values lie in {@code [0, rMax)}. A subclass
 * models another activation by overriding {@link #activate(CollectionProducer)}; the bound
 * described below holds for any activation whose values lie in {@code [0, rMax]}.</p>
 *
 * <h2>Integration</h2>
 * <p>One step is exponential Euler with the input to {@code f} held for the step: with
 * {@code d = exp(-dt / tau)},</p>
 * <pre>
 *   r' = d (.) r + (1 - d) (.) f(...)
 * </pre>
 * <p>{@code r'} is a convex combination of {@code r} and a value of {@code f} whenever
 * {@code tau > 0}, so with a bounded activation and initial rates in {@code [0, rMax]} the rates
 * stay in {@code [0, rMax]} for any step size and any {@code W}. Boundedness is a property of the
 * update, not of a well-chosen gain; whether the rates settle rather than move within the bounds
 * still depends on {@code g W}.</p>
 *
 * <h2>The step</h2>
 * <p>The population is a {@link DifferentiableTemporal}: {@link #getState()} is the rates,
 * {@link #getDrive()} the input and {@link #nextState()} the update above. {@link #tick()} is one
 * {@link OperationList} of two operations, following the step contract of the simulation loop
 * owner {@code SimulationRunner}: the update reads every unit's rate through {@code W r}, so it
 * assigns {@link #nextState()} to a next-state collection, and a later operation copies that back
 * over the rates. The population owns no loop; a {@code SimulationRunner} steps it.</p>
 *
 * <h2>Lifecycle</h2>
 * <p>The population owns its rates, next-state and input collections and releases them in
 * {@link #destroy()}. It borrows the weight matrix and the row scale; the caller manages their
 * lifetime and must keep them alive while a compiled step that reads them is in use. The scalar
 * constructor allocates its own gain, bias and time constant and releases them too; the
 * collection constructor borrows them under the same rule as the weights.</p>
 *
 * <p>It is a stateful system rather than a single-signal graph element, so it is neither a
 * {@link org.almostrealism.graph.Cell} nor a block.</p>
 *
 * @author Michael Murray
 */
public class RatePopulation implements DifferentiableTemporal, LayerFeatures, Destroyable {

	/** The number of units. */
	private final int count;

	/** The coupling matrix, {@code [count, count]}, borrowed. */
	private final PackedCollection weights;

	/** The per-row scale of {@code count} values, borrowed, or {@code null} for none. */
	private final Producer<PackedCollection> rowScale;

	/** The gain, one value or one per unit. */
	private final PackedCollection gain;

	/** The bias, one value per unit. */
	private final PackedCollection bias;

	/** The time constant, one value or one per unit. */
	private final PackedCollection timeConstant;

	/** Whether {@link #timeConstant} holds {@code log(tau)} rather than {@code tau}. */
	private final boolean logTimeConstant;

	/** Whether {@link #gain}, {@link #bias} and {@link #timeConstant} are owned by this population. */
	private final boolean ownsParameters;

	/** The gain given to the scalar constructor, or {@code NaN} for the collection constructor. */
	private final double scalarGain;

	/** The decay given by the scalar constructor's time constant, or {@code NaN}. */
	private final double scalarDecay;

	/** The time step. */
	private final double dt;

	/** The maximum rate, the upper bound of the activation. */
	private final double rMax;

	/** The rate of each unit, {@code [count]}. */
	private final PackedCollection rates;

	/** The next-state buffer the update writes before it is copied back, {@code [count]}. */
	private final PackedCollection next;

	/** The external drive of each unit, {@code [count]}. */
	private final PackedCollection input;

	/** The trainable parameters by name, in a fixed order. */
	private final Map<String, PackedCollection> parameters;

	/**
	 * Creates a population with one gain and one time constant for every unit and no bias. The
	 * gain, a zero bias and the time constant are allocated as collections owned by the
	 * population, so the step is the same program as for per-unit values. Its activation is the
	 * saturating rectifier {@code f(x) = rMax * tanh(max(x, 0) / rMax)} unless a subclass overrides
	 * {@link #activate(CollectionProducer)}.
	 *
	 * @param weights  the coupling matrix, {@code [n, n]}, row = target, column = source
	 * @param rowScale a producer of the per-row scale, {@code n} values, or {@code null} for none
	 * @param gain     the global gain
	 * @param dt       the time step
	 * @param tau      the rate time constant
	 * @param rMax     the maximum rate, the upper bound of the activation
	 * @throws IllegalArgumentException if {@code weights} is not square, the row scale has the
	 *                                  wrong size, or a time constant or {@code rMax} is not
	 *                                  positive
	 */
	public RatePopulation(PackedCollection weights, Producer<PackedCollection> rowScale,
						  double gain, double dt, double tau, double rMax) {
		this(weights, rowScale, PackedCollection.of(gain), new PackedCollection(weights.getShape().length(0)),
				PackedCollection.of(tau), false, true, gain, tau, dt, rMax);
	}

	/**
	 * Creates a population whose gain, bias and time constant are borrowed collections, read from
	 * device memory by every step. The caller manages their lifetime, as for the weights, and
	 * must keep every element of the time constant positive while a compiled step reads it.
	 *
	 * @param weights      the coupling matrix, {@code [n, n]}, row = target, column = source
	 * @param rowScale     a producer of the per-row scale, {@code n} values, or {@code null}
	 * @param gain         the gain, 1 or {@code n} values
	 * @param bias         the bias, {@code n} values
	 * @param timeConstant the rate time constant, 1 or {@code n} values, every one positive
	 * @param dt           the time step
	 * @param rMax         the maximum rate, the upper bound of the activation
	 * @throws IllegalArgumentException if {@code weights} is not square, a collection is null or
	 *                                  has the wrong size, or {@code dt} or {@code rMax} is not
	 *                                  positive
	 */
	public RatePopulation(PackedCollection weights, Producer<PackedCollection> rowScale,
						  PackedCollection gain, PackedCollection bias, PackedCollection timeConstant,
						  double dt, double rMax) {
		this(weights, rowScale, gain, bias, timeConstant, false, false, Double.NaN, Double.NaN, dt, rMax);
	}

	/**
	 * Creates a population whose time constant is trainable: like the collection constructor, but
	 * {@code logTimeConstant} holds {@code rho = log(tau)}, the step forms {@code tau = exp(rho)},
	 * and {@link #getParameters()} adds {@code "logTimeConstant"} after the bias.
	 *
	 * @param weights         the coupling matrix, {@code [n, n]}, row = target, column = source
	 * @param rowScale        a producer of the per-row scale, {@code n} values, or {@code null}
	 * @param gain            the gain, 1 or {@code n} values
	 * @param bias            the bias, {@code n} values
	 * @param logTimeConstant the logarithm of the rate time constant, 1 or {@code n} values
	 * @param dt              the time step
	 * @param rMax            the maximum rate, the upper bound of the activation
	 * @return the population, which borrows every collection it is given
	 * @throws IllegalArgumentException as for the collection constructor
	 */
	public static RatePopulation withLogTimeConstant(PackedCollection weights, Producer<PackedCollection> rowScale,
													 PackedCollection gain, PackedCollection bias,
													 PackedCollection logTimeConstant, double dt, double rMax) {
		return new RatePopulation(weights, rowScale, gain, bias, logTimeConstant, true, false,
				Double.NaN, Double.NaN, dt, rMax);
	}

	/**
	 * Shared constructor. When {@code ownsParameters} is set the gain, bias and time constant were
	 * allocated by the scalar constructor from {@code scalarGain} and {@code scalarTau}; they are
	 * released here if an argument is rejected, and by {@link #destroy()} otherwise.
	 *
	 * @param weights        the coupling matrix
	 * @param rowScale       the per-row scale, or {@code null}
	 * @param gain           the gain, 1 or {@code n} values
	 * @param bias           the bias, {@code n} values
	 * @param timeConstant   the time constant, or its logarithm, 1 or {@code n} values
	 * @param logarithmic    whether {@code timeConstant} holds {@code log(tau)}
	 * @param ownsParameters whether the gain, bias and time constant belong to this population
	 * @param scalarGain     the scalar constructor's gain, or {@code NaN}
	 * @param scalarTau      the scalar constructor's time constant, or {@code NaN}
	 * @param dt             the time step
	 * @param rMax           the maximum rate
	 */
	private RatePopulation(PackedCollection weights, Producer<PackedCollection> rowScale,
						   PackedCollection gain, PackedCollection bias, PackedCollection timeConstant,
						   boolean logarithmic, boolean ownsParameters, double scalarGain, double scalarTau,
						   double dt, double rMax) {
		TraversalPolicy shape = weights.getShape();
		this.count = shape.length(0);

		try {
			if (shape.getDimensions() != 2 || shape.length(0) != shape.length(1)) {
				throw new IllegalArgumentException("weights must be a square matrix, not " + shape);
			} else if (gain == null || bias == null || timeConstant == null) {
				throw new IllegalArgumentException("gain, bias and timeConstant must not be null");
			} else if (!(dt > 0.0) || (ownsParameters && !(scalarTau > 0.0))) {
				throw new IllegalArgumentException("dt and tau must be positive");
			} else if (!(rMax > 0.0)) {
				throw new IllegalArgumentException("rMax must be positive");
			} else if (rowScale != null && shape(rowScale).getTotalSizeLong() != count) {
				throw new IllegalArgumentException("rowScale must hold one value per unit (" + count + ")");
			}

			requireUnitOrBroadcast("gain", gain);
			requireUnitOrBroadcast("timeConstant", timeConstant);
			if (bias.getShape().getTotalSizeLong() != count) {
				throw new IllegalArgumentException("bias holds " + bias.getShape().getTotalSizeLong()
						+ " values; it must hold one per unit (" + count + ")");
			}
		} catch (IllegalArgumentException e) {
			if (ownsParameters) {
				throw Try.runAfterFailure(e, gain::destroy, bias::destroy, timeConstant::destroy);
			}

			throw e;
		}

		this.weights = weights;
		this.rowScale = rowScale;
		this.gain = gain;
		this.bias = bias;
		this.timeConstant = timeConstant;
		this.logTimeConstant = logarithmic;
		this.ownsParameters = ownsParameters;
		this.scalarGain = scalarGain;
		this.scalarDecay = ownsParameters ? Math.exp(-dt / scalarTau) : Double.NaN;
		this.dt = dt;
		this.rMax = rMax;
		this.rates = new PackedCollection(shape(count));
		this.next = new PackedCollection(shape(count));
		this.input = new PackedCollection(shape(count));
		this.parameters = buildParameters();
	}

	/**
	 * Throws unless {@code values} holds one value or one per unit.
	 *
	 * @param name   the parameter name, for the message
	 * @param values the collection to check
	 * @throws IllegalArgumentException if the size is neither 1 nor the unit count
	 */
	private void requireUnitOrBroadcast(String name, PackedCollection values) {
		long size = values.getShape().getTotalSizeLong();
		if (size != 1 && size != count) {
			throw new IllegalArgumentException(name + " holds " + size
					+ " values; it must hold 1 or one per unit (" + count + ")");
		}
	}

	/**
	 * Builds the unmodifiable, insertion-ordered parameter map.
	 *
	 * @return the parameters by name
	 */
	private Map<String, PackedCollection> buildParameters() {
		Map<String, PackedCollection> map = new LinkedHashMap<>();
		map.put("weights", weights);
		map.put("gain", gain);
		map.put("bias", bias);
		if (logTimeConstant) map.put("logTimeConstant", timeConstant);
		return Collections.unmodifiableMap(map);
	}

	/**
	 * Applies the activation to the total input of each unit. The default is the saturating
	 * rectifier {@code rMax * tanh(max(x, 0) / rMax)}, whose values lie in {@code [0, rMax)}. A
	 * subclass that models a different activation overrides this method; the bound on the rates
	 * holds when its values lie in {@code [0, }{@link #getMaxRate()}{@code ]}.
	 *
	 * @param x a producer of the total input of each unit
	 * @return a producer of the activated values
	 */
	protected CollectionProducer activate(CollectionProducer x) {
		return tanh(rectify(x).divide(rMax)).multiply(rMax);
	}

	/**
	 * Returns the coupling input of every unit, {@code s (.) (W r)}, or {@code W r} when there is
	 * no row scale.
	 *
	 * @return a producer of the {@code [count]} coupling input
	 */
	public CollectionProducer couplingInput() {
		CollectionProducer product = matmul(cp(weights), cp(rates)).reshape(shape(count));
		return rowScale == null ? product : multiply(rowScale, product);
	}

	/**
	 * Returns a producer of one value per unit from a collection of 1 or {@code count} values. A
	 * single value is repeated explicitly, so that the gradient with respect to it is the sum of
	 * the per-unit gradients.
	 *
	 * @param values a collection of 1 or {@code count} values
	 * @return a producer of {@code count} values
	 */
	protected CollectionProducer perUnit(PackedCollection values) {
		if (values.getShape().getTotalSizeLong() == 1) {
			return repeat(count, cp(values)).reshape(shape(count));
		}

		return cp(values).reshape(shape(count));
	}

	/**
	 * Returns the per-step decay of every unit, {@code exp(-dt / tau)}, formed in the graph.
	 *
	 * @return a producer of {@code count} decay factors
	 */
	public CollectionProducer decay() {
		CollectionProducer tau = logTimeConstant ? exp(perUnit(timeConstant)) : perUnit(timeConstant);
		return exp(constant(shape(count), -dt).divide(tau));
	}

	/**
	 * Returns the exponential-Euler update of the rates,
	 * {@code d (.) r + (1 - d) (.) f(g (.) s (.) (W r) + b + input)}.
	 *
	 * @return a producer of the next rates, {@code [count]}
	 */
	@Override
	public CollectionProducer nextState() {
		CollectionProducer target = activate(perUnit(gain).multiply(couplingInput())
				.add(cp(bias)).add(cp(input)));
		CollectionProducer d = decay();
		return d.multiply(cp(rates)).add(constant(shape(count), 1.0).subtract(d).multiply(target));
	}

	/**
	 * Returns one step of the dynamics: {@link #nextState()} assigned into the next-state buffer,
	 * then the copy back over the rates.
	 *
	 * @return the two operations of one step
	 */
	@Override
	public Supplier<Runnable> tick() {
		OperationList tick = new OperationList("Rate Population Step");
		tick.add(a("rateUpdate", cp(next), nextState()));
		tick.add(a("rateCopyBack", cp(rates), cp(next)));
		return tick;
	}

	/** Returns the number of units. */
	public int getCount() { return count; }

	/**
	 * Returns the per-step decay factor {@code exp(-dt / tau)} given to the scalar constructor.
	 *
	 * @return the decay of a population built with one scalar time constant
	 * @throws IllegalStateException if the population was built with a time-constant collection,
	 *                               whose values are device memory the host does not read
	 * @deprecated the time constant is a collection; use {@link #getTimeConstants()}
	 */
	@Deprecated
	public double getDecay() {
		if (!ownsParameters) {
			throw new IllegalStateException("The decay is defined only for the scalar constructor");
		}

		return scalarDecay;
	}

	/** Returns the maximum rate, the upper bound of the activation. */
	public double getMaxRate() { return rMax; }

	/**
	 * Returns the gain given to the scalar constructor.
	 *
	 * @return the gain of a population built with one scalar gain
	 * @throws IllegalStateException if the population was built with a gain collection, whose
	 *                               values are device memory the host does not read
	 * @deprecated the gain is a collection; use {@link #getGainValues()}
	 */
	@Deprecated
	public double getGain() {
		if (!ownsParameters) {
			throw new IllegalStateException("The scalar gain is defined only for the scalar constructor");
		}

		return scalarGain;
	}

	/** Returns the gain collection, 1 or {@code count} values. */
	public PackedCollection getGainValues() { return gain; }

	/** Returns the bias collection, {@code count} values. */
	public PackedCollection getBias() { return bias; }

	/**
	 * Returns the time-constant collection, 1 or {@code count} values. It holds {@code log(tau)}
	 * when {@link #isLogTimeConstant()}.
	 *
	 * @return the time-constant collection
	 */
	public PackedCollection getTimeConstants() { return timeConstant; }

	/** Returns whether the time constant is held as its logarithm and is a trainable parameter. */
	public boolean isLogTimeConstant() { return logTimeConstant; }

	/** Returns the time step. */
	public double getTimeStep() { return dt; }

	/** Returns the borrowed coupling matrix. */
	public PackedCollection getWeights() { return weights; }

	/**
	 * Returns the rate of each unit, {@code [count]}. The caller may write an initial state into
	 * it before a simulation starts.
	 *
	 * @return the rates
	 */
	public PackedCollection getRates() { return rates; }

	/**
	 * Returns the external drive of each unit, {@code [count]}, initially zero. It is read by
	 * every step, so writing it (directly before a run, or through a boundary input) changes the
	 * drive from the next step on.
	 *
	 * @return the input collection
	 */
	public PackedCollection getInput() { return input; }

	/** Returns the rates, the state of the {@link DifferentiableTemporal} step. */
	@Override
	public PackedCollection getState() { return rates; }

	/** Returns the input, the drive of the {@link DifferentiableTemporal} step. */
	@Override
	public PackedCollection getDrive() { return input; }

	/**
	 * Returns {@code "weights"}, {@code "gain"} and {@code "bias"}, in that order, followed by
	 * {@code "logTimeConstant"} for a population built by {@link #withLogTimeConstant}.
	 *
	 * @return the trainable parameters by name
	 */
	@Override
	public Map<String, PackedCollection> getParameters() { return parameters; }

	/**
	 * Releases the rates, next-state and input collections, and the gain, bias and time constant
	 * when the scalar constructor allocated them. Borrowed collections are not released.
	 */
	@Override
	public void destroy() {
		List<Runnable> releases = new ArrayList<>(List.of(rates::destroy, next::destroy, input::destroy));
		if (ownsParameters) {
			releases.add(gain::destroy);
			releases.add(bias::destroy);
			releases.add(timeConstant::destroy);
		}

		Try.runAll(releases);
	}
}
