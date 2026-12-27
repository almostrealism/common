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

package org.almostrealism.studio.routing;

import org.almostrealism.io.ConsoleFeatures;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * A scene's mixdown routing: the {@link MixdownRouting} it was given (from its settings),
 * the most recent {@link MixdownRoutingResolution} recorded for it, and the listeners told
 * when that outcome changes. An application observes a fallback here to tell the user that
 * the bundled default is playing instead of their routing.
 *
 * <p>Thread-safe: resolutions are recorded from whichever thread builds a runner, and
 * listeners are invoked on that thread, so a UI listener must marshal to its own thread.
 * Changing the source and recording a resolution are serialised, and a resolution of a
 * routing other than the current source is ignored, so a runner that resolved the previous
 * routing can never report its outcome after the source has changed. Listeners are told
 * while that order is held, so they hear outcomes in the order they were recorded; a
 * listener must therefore return promptly and must not wait on another thread that changes
 * this state.</p>
 */
public class MixdownRoutingState implements ConsoleFeatures {
	/** The routing the scene was given. */
	private volatile MixdownRouting source = MixdownRouting.bundledDefault();

	/** The most recently recorded resolution, or {@code null} before the first. */
	private volatile MixdownRoutingResolution status;

	/** Serialises source changes, recording, and the listener calls a recording makes. */
	private final Object lock = new Object();

	/** Listeners told when the recorded outcome changes. */
	private final List<Consumer<MixdownRoutingResolution>> listeners = new CopyOnWriteArrayList<>();

	/**
	 * Returns the routing the scene was given.
	 *
	 * @return the routing source, never {@code null}
	 */
	public MixdownRouting getSource() { return source; }

	/**
	 * Sets the routing the scene uses. A change clears the recorded resolution (the new
	 * routing has not been resolved yet); listeners hear of it at the next
	 * {@link #record(MixdownRoutingResolution)}.
	 *
	 * @param source the routing, or {@code null} for the bundled default
	 */
	public void setSource(MixdownRouting source) {
		MixdownRouting next = source == null ? MixdownRouting.bundledDefault() : source;
		synchronized (lock) {
			if (!Objects.equals(this.source, next)) {
				this.source = next;
				this.status = null;
			}
		}
	}

	/**
	 * Returns the most recently recorded resolution.
	 *
	 * @return the resolution, or {@code null} when the current routing has not been resolved
	 */
	public MixdownRoutingResolution getStatus() { return status; }

	/**
	 * Records a resolution of this scene's routing and, when its outcome differs from the
	 * previous one, tells the listeners. A fallback is also logged. A resolution of a routing
	 * that is no longer the source (one resolved before {@link #setSource} changed it) is
	 * stale and ignored. A listener that throws is logged and does not stop the others or the
	 * caller (which may be a render path).
	 *
	 * @param resolution the resolution to record
	 * @return true when the resolution was recorded, false when it was {@code null} or stale
	 */
	public boolean record(MixdownRoutingResolution resolution) {
		if (resolution == null) return false;

		synchronized (lock) {
			if (!resolution.getRequested().equals(source)) return false;

			MixdownRoutingResolution previous = status;
			status = resolution;
			if (resolution.sameOutcome(previous)) return true;

			if (resolution.isFallback()) {
				warn("Mixdown routing not used (" + resolution.getFailedCheck()
						+ " check failed); using the bundled default: " + resolution.getDetail());
			}

			for (Consumer<MixdownRoutingResolution> listener : listeners) {
				try {
					listener.accept(resolution);
				} catch (RuntimeException e) {
					warn("Mixdown routing listener failed", e);
				}
			}
			return true;
		}
	}

	/**
	 * Gives the scene a routing that has already been checked and passed, together with the
	 * outcome of that check, in one step: the source becomes the resolution's routing and the
	 * resolution is recorded as for {@link #record(MixdownRoutingResolution)}, under the
	 * lock {@link #setSource} and {@link #record} take, so no recording can come between
	 * them. A routing that failed its check is never adopted, so the state never holds a routing that is known not to work. Use
	 * {@code AudioSceneRealtimeRunner.checkRouting} to produce the resolution without changing
	 * the scene.
	 *
	 * @param resolution the passed check of the routing to use
	 * @return true when the routing was adopted, false when the resolution was {@code null}
	 *         or a fallback (in which case nothing changed)
	 */
	public boolean adopt(MixdownRoutingResolution resolution) {
		if (resolution == null || resolution.isFallback()) return false;

		synchronized (lock) {
			setSource(resolution.getRequested());
			return record(resolution);
		}
	}

	/**
	 * Adds a listener told whenever the recorded outcome changes.
	 *
	 * @param listener the listener
	 */
	public void addListener(Consumer<MixdownRoutingResolution> listener) {
		listeners.add(Objects.requireNonNull(listener));
	}

	/**
	 * Removes a listener added with {@link #addListener(Consumer)}.
	 *
	 * @param listener the listener
	 */
	public void removeListener(Consumer<MixdownRoutingResolution> listener) {
		listeners.remove(listener);
	}
}
