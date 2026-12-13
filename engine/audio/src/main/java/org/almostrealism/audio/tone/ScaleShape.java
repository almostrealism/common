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

package org.almostrealism.audio.tone;

import java.util.Arrays;

/**
 * The system-independent shape of a scale or mode: an interval pattern plus an
 * advisory name. This is the generalisation of a fixed Major/Minor enum —
 * major and minor are two Western shapes ({@link WesternScales#majorShape()},
 * {@link WesternScales#minorShape()}), and a church mode, a custom scale, or a
 * future non-12-tone scale is just another interval pattern.
 *
 * <p>The {@linkplain #intervals() intervals} are the step sizes (in the pitch
 * system's own steps) from the tonic to each successive note, and they are
 * <strong>authoritative</strong>: {@link #toScale(KeyPosition, int)} reconstructs
 * a {@link Scale} from them alone, with no registry lookup, so any shape
 * round-trips even when no reader recognises its {@linkplain #name() name}. The
 * name is advisory — it exists for display and for recognising well-known modes
 * — and is deliberately excluded from {@link #equals(Object) identity}: two
 * shapes with the same intervals are the same shape whatever they are called.</p>
 */
public final class ScaleShape {
	/** The step sizes from the tonic, in the pitch system's own steps. */
	private final int[] intervals;

	/** An advisory display name for a well-known mode, or {@code null}. */
	private final String name;

	/**
	 * Creates a scale shape from an interval pattern and an advisory name.
	 *
	 * @param intervals the step sizes from the tonic; copied defensively
	 * @param name      an advisory display name, or {@code null}
	 */
	public ScaleShape(int[] intervals, String name) {
		this.intervals = intervals.clone();
		this.name = name;
	}

	/**
	 * Returns the step sizes from the tonic, in the pitch system's own steps.
	 *
	 * @return a copy of the interval pattern
	 */
	public int[] intervals() { return intervals.clone(); }

	/**
	 * Returns the advisory display name, or {@code null} when the shape is
	 * unnamed.
	 *
	 * @return the name, or {@code null}
	 */
	public String name() { return name; }

	/**
	 * Reconstructs a concrete {@link Scale} by walking this shape's intervals
	 * from the given tonic.
	 *
	 * @param <T>     the key-position type of the tonic
	 * @param tonic   the note the scale starts on
	 * @param octaves the number of times the interval pattern repeats
	 * @return the scale
	 */
	public <T extends KeyPosition<T>> Scale<T> toScale(T tonic, int octaves) {
		return new SetIntervalScale<>(tonic, octaves, intervals.clone());
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) return true;
		if (!(o instanceof ScaleShape)) return false;
		return Arrays.equals(intervals, ((ScaleShape) o).intervals);
	}

	@Override
	public int hashCode() {
		return Arrays.hashCode(intervals);
	}

	@Override
	public String toString() {
		return (name == null ? "scale" : name) + Arrays.toString(intervals);
	}
}
