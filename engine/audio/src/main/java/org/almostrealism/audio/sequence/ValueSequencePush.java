/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.audio.sequence;

import io.almostrealism.code.ArgumentProvider;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.Scope;
import org.almostrealism.CodeFeatures;
import org.almostrealism.algebra.computations.Switch;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.temporal.BaseAudioData;

/**
 * Pushes the current value from a sequence into an output collection based on
 * the wave position and duration. Uses a switch statement to select the appropriate
 * value producer from the sequence choices.
 *
 * @see ValueSequenceCell
 * @see ValueSequenceComputation
 */
public class ValueSequencePush extends ValueSequenceComputation implements CodeFeatures {
	/** Switch expression that selects the active value producer based on sequence position. */
	private final Switch choice;

	/**
	 * Creates a repeating ValueSequencePush that selects among the given choices.
	 *
	 * @param data           audio state data for wave position tracking
	 * @param durationFrames duration of each step in frames
	 * @param output         output buffer that receives the selected value
	 * @param choices        value producers, one per step in the sequence
	 */
	public ValueSequencePush(BaseAudioData data,
							 Producer<PackedCollection> durationFrames,
							 PackedCollection output,
							 Producer<PackedCollection>... choices) {
		this(data, durationFrames, output, true, choices);
	}

	/**
	 * Creates a ValueSequencePush with configurable repeat behavior.
	 *
	 * @param data           audio state data for wave position tracking
	 * @param durationFrames duration of each step in frames
	 * @param output         output buffer that receives the selected value
	 * @param repeat         whether the sequence repeats after the last step
	 * @param choices        value producers, one per step in the sequence
	 */
	public ValueSequencePush(BaseAudioData data,
							 Producer<PackedCollection> durationFrames,
							 PackedCollection output, boolean repeat,
							 Producer<PackedCollection>... choices) {
		super(data, durationFrames, output, repeat, choices);
		choice = new Switch(divide(wavePosition(), durationFrames()),
						choices(in -> a(1, output(), in)));
	}

	/**
	 * Prepares the switch along with this computation, whose scope contains it.
	 *
	 * @param manager the scope input manager
	 * @param context the kernel structure context
	 */
	@Override
	protected void prepareDependents(ArgumentProvider manager, KernelStructureContext context) {
		choice.prepareScope(manager, context);
	}

	@Override
	public void prepareScope(ArgumentProvider manager, KernelStructureContext context) {
		super.prepareScope(manager, context);

		scope = createScope(Scope::new);
		scope.add(choice.getScope(context));
	}
}
