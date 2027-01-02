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

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.time.Temporal;

import java.util.function.Supplier;

/**
 * A stateful cell that maintains cached values across processing cycles.
 * CachedStateCell implements a double-buffering pattern where incoming data is
 * stored in a cached value, and on each tick, the cached value is transferred
 * to an output value that is then propagated downstream.
 *
 * <p>This cell is essential for temporal processing where values need to be
 * accumulated or delayed across time steps. It implements both {@link Temporal}
 * for time-based processing and {@link Factor} for functional composition.</p>
 *
 * <h2>Double-Buffering Pattern</h2>
 * <p>The cell maintains two values:</p>
 * <ul>
 *   <li><b>cachedValue</b> - Accumulates incoming data via {@link #push(Producer)}</li>
 *   <li><b>outValue</b> - The value propagated downstream, updated on each tick</li>
 * </ul>
 *
 * <p>On each {@link #tick()}, the cached value is pushed downstream and
 * the cache is reset. When the downstream receptor is a {@link SummationCell},
 * the cached value is forwarded directly without updating outValue (see
 * {@link #tick()} for details). For all other receptors, the
 * cached value is first copied to outValue before being pushed. When no receptor
 * is set, only the outValue copy and reset are performed.</p>
 *
 * <p>Each value is allocated when it is first used, so a cell that is never pushed
 * to or ticked holds no memory.</p>
 *
 * <h2>Lifecycle</h2>
 * <ol>
 *   <li>{@link #setup()} - Resets the cached value, and the output value if ticks write it</li>
 *   <li>{@link #push(Producer)} - Stores incoming data to the cached value</li>
 *   <li>{@link #tick()} - Pushes cached value downstream, resets cache</li>
 *   <li>{@link #next()} - Returns a producer for the current output value</li>
 * </ol>
 *
 * <h2>Implementation Requirements</h2>
 * <p>Subclasses must implement:</p>
 * <ul>
 *   <li>{@link #assign(Producer, Producer)} - How to copy a value from one location to another</li>
 *   <li>{@link #reset(Producer)} - How to reset a value to its initial state</li>
 * </ul>
 *
 * @param <T> the type of data processed, typically {@link org.almostrealism.collect.PackedCollection}
 * @see FilteredCell
 * @see Temporal
 * @author Michael Murray
 */
public abstract class CachedStateCell<T> extends FilteredCell<T> implements Factor<T>, Source<T>, Temporal {
	/** The buffer that accumulates pushed values between ticks, or null until it is first used. */
	private T cachedValue;

	/**
	 * The snapshot of {@link #cachedValue} forwarded downstream when {@link #tick()} is called, or
	 * null until it is first used.
	 */
	private T outValue;

	/**
	 * Creates a new CachedStateCell whose cache and output are each allocated, by
	 * {@link #createValue()}, when they are first used.
	 */
	public CachedStateCell() {
		super(null);
		setFilter(this);
	}

	/**
	 * Allocates a new blank value of type T, which the cell then owns. Called for the cached
	 * and the output value when each is first used, and again after {@link #destroyValues()}.
	 *
	 * @return a new blank value
	 */
	protected abstract T createValue();

	/**
	 * Returns the current cached value, allocating it if this is its first use.
	 *
	 * @return the cached value that will be transferred to output on the next tick
	 */
	public synchronized T getCachedValue() {
		if (cachedValue == null) cachedValue = createValue();
		return cachedValue;
	}

	/**
	 * Returns the current output value, allocating it if this is its first use.
	 *
	 * @return the output value that is propagated downstream
	 */
	protected synchronized T getOutputValue() {
		if (outValue == null) outValue = createValue();
		return outValue;
	}

	/**
	 * Releases the cached and output values that have been allocated. Operations built from this
	 * cell before then can no longer be run; if the cell is used again it allocates new values.
	 */
	protected synchronized void destroyValues() {
		Destroyable.destroy(cachedValue);
		Destroyable.destroy(outValue);
		cachedValue = null;
		outValue = null;
	}

	/**
	 * Returns a producer for the output value. The input parameter is ignored
	 * as this cell always outputs its stored output value.
	 *
	 * @param value ignored - the cell outputs its stored value regardless
	 * @return a producer for the output value
	 */
	@Override
	public Producer<T> getResultant(Producer<T> value) {
		return p(getOutputValue());
	}

	/**
	 * Returns a producer for the next output value.
	 * Implements the {@link Source} interface.
	 *
	 * @return a producer for the output value
	 */
	@Override
	public Producer<T> next() { return getResultant(null); }

	/**
	 * Always returns false as this cell continues producing values indefinitely.
	 *
	 * @return false
	 */
	@Override
	public boolean isDone() { return false; }

	/**
	 * Stores the incoming data into the cached value.
	 * This overrides the default push behavior to accumulate data for the next tick.
	 *
	 * @param protein the incoming data producer
	 * @return operations to assign the incoming data to the cache
	 */
	@Override
	public Supplier<Runnable> push(Producer<T> protein) {
		return assign(p(getCachedValue()), protein);
	}

	/**
	 * Pushes the current value through the parent class's push mechanism.
	 * Used internally during tick processing.
	 *
	 * @return operations to push the value downstream
	 */
	protected Supplier<Runnable> pushValue() {
		return super.push(null);
	}

	/**
	 * Abstract method to assign a value from one producer to another.
	 * Subclasses must implement this to define how data is copied.
	 *
	 * @param out the destination producer
	 * @param in the source producer
	 * @return operations to perform the assignment
	 */
	protected abstract Supplier<Runnable> assign(Producer<T> out, Producer<T> in);

	/**
	 * Abstract method to reset a value to its initial state.
	 * Subclasses must implement this to define how data is cleared.
	 *
	 * @param out the producer to reset
	 * @return operations to perform the reset
	 */
	protected abstract Supplier<Runnable> reset(Producer<T> out);

	/**
	 * Resets the values {@link #tick()} uses to their initial states: always the cached value, and
	 * the output value unless this cell {@link #forwardsDirectly(Receptor) forwards directly} to its
	 * receptor. Ticks never write the output value of a cell that does, so there is nothing to
	 * reset and it is not allocated for the purpose.
	 *
	 * @return operations to reset the values
	 */
	@Override
	public Supplier<Runnable> setup() {
		String name = getClass().getSimpleName();
		if (name == null || name.length() <= 0) name = "anonymous";
		OperationList reset = new OperationList(name + " Setup");
		reset.add(reset(p(getCachedValue())));
		if (!forwardsDirectly(getReceptor())) reset.add(reset(p(getOutputValue())));
		return reset;
	}

	/**
	 * Performs the tick operation: pushes the cached value downstream
	 * and resets the cache.
	 *
	 * <p>This is the core temporal processing method that should be called
	 * once per time step in temporal processing scenarios.</p>
	 *
	 * <p>When the downstream receptor is a {@link SummationCell}, the cached
	 * value is pushed directly to it without copying through the intermediate
	 * outValue buffer. The SummationCell's {@code push()} accumulates the value
	 * immediately, so copying through outValue is redundant. Note that outValue
	 * is <strong>not</strong> updated in this path; external consumers that call
	 * {@link #getResultant(io.almostrealism.relation.Producer)} or {@link #next()}
	 * between ticks will see stale data.</p>
	 *
	 * <p>Otherwise the cached value is first copied to outValue (so that
	 * {@link #getResultant(io.almostrealism.relation.Producer)} and {@link #next()}
	 * return current data), then outValue is pushed to the receptor, if there is one.
	 * A receptor such as {@link FilteredCell} may keep the producer pushed into it and
	 * evaluate it later, during its own tick. By then the cache has been reset, but
	 * outValue holds the value of the frame until the next tick.</p>
	 *
	 * <p>Whether the copy is skipped is decided by {@link #forwardsDirectly(Receptor)}.</p>
	 *
	 * @return operations to perform the tick
	 */
	@Override
	public Supplier<Runnable> tick() {
		String name = getClass().getSimpleName();
		if (name == null || name.length() <= 0) name = "anonymous";
		OperationList tick = new OperationList("CachedStateCell (" + name + ") Tick");

		Receptor<T> receptor = getReceptor();
		boolean direct = forwardsDirectly(receptor);

		if (!direct) tick.add(assign(p(getOutputValue()), p(getCachedValue())));
		if (receptor != null) tick.add(receptor.push(p(direct ? getCachedValue() : getOutputValue())));
		tick.add(reset(p(getCachedValue())));

		return tick;
	}

	/**
	 * Returns whether {@link #tick()} pushes the cached value to the given receptor directly,
	 * without first copying it to the output value, which {@link #setup()} then leaves alone.
	 * That is safe only when every operation the receptor returns reads the pushed value when it
	 * runs, before the cache is reset, and does not keep the producer to evaluate later. A
	 * {@link SummationCell} adds the value as soon as it is pushed, so it is forwarded directly.
	 *
	 * @param receptor the receptor of this cell, or null
	 * @return true if the cached value is pushed without copying it to the output value
	 */
	protected boolean forwardsDirectly(Receptor<T> receptor) {
		return receptor instanceof SummationCell;
	}
}
