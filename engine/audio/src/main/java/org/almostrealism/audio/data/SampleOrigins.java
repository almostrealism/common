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

package org.almostrealism.audio.data;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Every place one sample's content was obtained from, in the order they were recorded, as
 * held by its {@link WaveDetails}. Because records are keyed by content, the same sound
 * obtained from two packs is one record with two origins. An origin equal to one already
 * held (all three components equal) is never held twice.
 *
 * <p>The first origin is the one an earlier release, which knew only a single origin,
 * stored and reads; the rest follow it.</p>
 */
public final class SampleOrigins {
	/** The recorded origins, first recorded first; never holds {@code null} or two equal origins. */
	private final List<SampleOrigin> origins = new ArrayList<>();

	/**
	 * Returns the first origin recorded.
	 *
	 * @return the first origin, or {@code null} when none was recorded
	 */
	public SampleOrigin first() {
		return origins.isEmpty() ? null : origins.get(0);
	}

	/**
	 * Returns whether no origin has been recorded.
	 *
	 * @return {@code true} when there is no origin
	 */
	public boolean isEmpty() {
		return origins.isEmpty();
	}

	/**
	 * Returns whether an origin equal to the given one (all three components equal) is held.
	 *
	 * @param origin the origin to look for
	 * @return {@code true} if an equal origin is held; {@code false} for {@code null}
	 */
	public boolean contains(SampleOrigin origin) {
		return origin != null && origins.contains(origin);
	}

	/**
	 * Returns every recorded origin, the first recorded first.
	 *
	 * @return an unmodifiable copy of the origins; empty when none was recorded
	 */
	public List<SampleOrigin> all() {
		return Collections.unmodifiableList(new ArrayList<>(origins));
	}

	/**
	 * Replaces every recorded origin with the given one, exactly as provided.
	 *
	 * @param origin the only origin from now on, or {@code null} to clear every origin
	 */
	public void set(SampleOrigin origin) {
		origins.clear();
		if (origin != null) origins.add(origin);
	}

	/**
	 * Records one more origin after those already held, unless an equal one is held.
	 *
	 * @param added the origin to record; {@code null} records nothing
	 * @return {@code true} if the recorded origins changed
	 */
	public boolean add(SampleOrigin added) {
		if (added == null || origins.contains(added)) return false;
		origins.add(added);
		return true;
	}

	/**
	 * Replaces every recorded origin with exactly those of {@code other}, in its order.
	 *
	 * @param other the origins to hold from now on
	 */
	public void setAll(SampleOrigins other) {
		List<SampleOrigin> replacement = other.all();
		origins.clear();
		origins.addAll(replacement);
	}
}
