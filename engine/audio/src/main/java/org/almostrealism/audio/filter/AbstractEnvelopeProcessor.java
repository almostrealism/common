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

package org.almostrealism.audio.filter;

import org.almostrealism.collect.PackedCollection;

/**
 * Base class for {@link EnvelopeProcessor} implementations that shape audio with an
 * ADSR (Attack-Decay-Sustain-Release) envelope.
 *
 * <p>The ADSR parameters are held as five single-element {@link PackedCollection}s so
 * that the {@linkplain #envelope() envelope section} compiled from them can be updated
 * at runtime through the {@link EnvelopeProcessor} setters without recompiling. This
 * class owns that parameter block — its allocation, the setters that write into it, and
 * the {@link EnvelopeSection} built from it — so that every processor driven by the same
 * ADSR controls shares one definition of them rather than copying it.</p>
 *
 * @see FilterEnvelopeProcessor
 * @see MultiOrderFilterEnvelopeProcessor
 */
public abstract class AbstractEnvelopeProcessor implements EnvelopeProcessor, EnvelopeFeatures {
	/** Single-element collection holding the total envelope duration in seconds. */
	private final PackedCollection duration;

	/** Single-element collection holding the envelope attack time in seconds. */
	private final PackedCollection attack;

	/** Single-element collection holding the envelope decay time in seconds. */
	private final PackedCollection decay;

	/** Single-element collection holding the envelope sustain level (0.0–1.0). */
	private final PackedCollection sustain;

	/** Single-element collection holding the envelope release time in seconds. */
	private final PackedCollection release;

	/**
	 * Allocates the five single-element collections that hold the ADSR parameters.
	 */
	protected AbstractEnvelopeProcessor() {
		duration = new PackedCollection(1);
		attack = new PackedCollection(1);
		decay = new PackedCollection(1);
		sustain = new PackedCollection(1);
		release = new PackedCollection(1);
	}

	/**
	 * Builds the ADSR {@link EnvelopeSection} from the current parameter collections.
	 *
	 * <p>The section reads the parameters through {@link #cp(PackedCollection)}, so later
	 * setter calls are reflected without rebuilding it.</p>
	 *
	 * @return an envelope section driven by this processor's ADSR parameters
	 */
	protected EnvelopeSection envelope() {
		return envelope(cp(duration), cp(attack), cp(decay), cp(sustain), cp(release));
	}

	/**
	 * Releases the native memory backing the ADSR parameter collections.
	 *
	 * <p>Intended for subclasses that manage their own lifecycle; the parameter block is
	 * owned here, so its destruction belongs here too.</p>
	 */
	protected void destroyParameters() {
		duration.destroy();
		attack.destroy();
		decay.destroy();
		sustain.destroy();
		release.destroy();
	}

	@Override
	public void setDuration(double duration) {
		this.duration.set(0, duration);
	}

	@Override
	public void setAttack(double attack) {
		this.attack.set(0, attack);
	}

	@Override
	public void setDecay(double decay) {
		this.decay.set(0, decay);
	}

	@Override
	public void setSustain(double sustain) {
		this.sustain.set(0, sustain);
	}

	@Override
	public void setRelease(double release) {
		this.release.set(0, release);
	}
}
