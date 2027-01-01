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

package org.almostrealism.time;

import io.almostrealism.lifecycle.Lifecycle;
import io.almostrealism.lifecycle.Setup;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.Map;

/**
 * A {@link Temporal} whose step is exposed as a producer of the next state, so that the step can
 * be differentiated and a recurrent system can be run backward over a stored trajectory
 * ({@link TemporalAdjoint}).
 *
 * <p>The step is {@code r_{t+1} = F(r_t, u_t, θ)}: {@link #getState()} is {@code r},
 * {@link #getDrive()} is {@code u}, the collections of {@link #getParameters()} are {@code θ} and
 * {@link #nextState()} is {@code F}.</p>
 *
 * <h2>The tick contract</h2>
 * <p>{@link #tick()} must be exactly "assign {@link #nextState()} to a next-state buffer, then copy
 * that buffer back over {@link #getState()}". The interface supplies no default tick, because the
 * next-state buffer and the operation names belong to the system.</p>
 *
 * <h2>State completeness</h2>
 * <p>A trainer restores the system from what it recorded: each sample starts from an initial state
 * written into {@link #getState()}, and the adjoint sweep restores {@code (r_t, u_t)} into
 * {@link #getState()} and {@link #getDrive()}. That is correct only if those two collections are
 * everything the step reads that changes from step to step. An implementation therefore
 * guarantees that:</p>
 * <ul>
 *   <li>{@link #nextState()} depends only on {@link #getState()}, {@link #getDrive()}, the
 *       collections of {@link #getParameters()} and values that never change during or between
 *       runs (for example a borrowed matrix that is not trained). There is no hidden recurrent
 *       state: no step counter of the system's own (and no read of a runner's time), no random
 *       state, and no buffer other than {@link #getState()} whose value carries from one step into
 *       the next.</li>
 *   <li>A <em>scratch buffer</em> is allowed: a collection the tick writes in full before it reads
 *       it, within the same tick, such as the next-state buffer of the tick contract.
 *       {@link #nextState()} itself never reads a scratch buffer, and nothing records or restores
 *       one. A buffer a step reads before writing, or writes only in part, is recurrent state and
 *       must be packed into {@link #getState()}.</li>
 *   <li>If the system is a {@link Setup} or a {@link Lifecycle}, its setup and reset may write
 *       {@link #getState()} but must not change {@link #getDrive()}'s meaning, the parameters or
 *       anything else {@link #nextState()} reads.</li>
 * </ul>
 * <p>This is a documented contract, not a runtime check. A system with several state vectors
 * packs them into one state collection.</p>
 *
 * @see TemporalAdjoint
 * @see SimulationRunner#recordBeforeStep(io.almostrealism.relation.Producer, int, int)
 *
 * @author Michael Murray
 */
public interface DifferentiableTemporal extends Temporal {
	/**
	 * Returns the state the step reads and replaces.
	 *
	 * @return the state collection
	 */
	PackedCollection getState();

	/**
	 * Returns the external drive the step reads, written by the caller or by a boundary input.
	 *
	 * @return the drive collection
	 */
	PackedCollection getDrive();

	/**
	 * Returns the producer of the next state, built over {@code cp(getState())},
	 * {@code cp(getDrive())} and the parameters. It is the same expression {@link #tick()} assigns
	 * into the next-state buffer. Each call may build a new producer.
	 *
	 * @return a producer of the next state, shaped like {@link #getState()}
	 */
	CollectionProducer nextState();

	/**
	 * Returns the device-read collections the step depends on and a trainer may update, keyed by a
	 * name that is stable for the system and unique within it. The map is unmodifiable and
	 * insertion-ordered, built once, so repeated calls return the same names in the same order;
	 * its values are the collections themselves, not copies, because a trainer updates them in
	 * place.
	 *
	 * @return the trainable parameters by name
	 */
	Map<String, PackedCollection> getParameters();
}
